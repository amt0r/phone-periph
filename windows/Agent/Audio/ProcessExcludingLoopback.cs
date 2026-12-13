using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Second <see cref="ILoopbackSource"/> implementation using the Windows 10/11 Process Loopback API
/// (<c>ActivateAudioInterfaceAsync</c> with <c>VAD\Process_Loopback</c>,
/// <c>AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK</c>, and
/// <c>PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE</c> targeting our own PID).
/// Automatically used by <see cref="Features.PcAudioFeature"/> whenever <see cref="Features.PhoneAudioFeature"/>
/// is active so phone audio played on the PC is never looped back to the phone.
/// </summary>
public sealed class ProcessExcludingLoopback : ILoopbackSource, IDisposable
{
    public const string SourceId = "process-excluding-loopback";
    private const string VirtualAudioDeviceProcessLoopback = @"VAD\Process_Loopback";

    private const uint AudclntStreamFlagsLoopback = 0x00020000;
    private const uint AudclntStreamFlagsAutoconvertPcm = 0x80000000;
    private const uint AudclntStreamFlagsSrcDefaultQuality = 0x08000000;
    private const uint AudclntBufferFlagsSilent = 0x2;

    private readonly ILogger<ProcessExcludingLoopback> _logger;
    private readonly SemaphoreSlim _lifecycleGate = new(1, 1);

    private Thread? _captureThread;
    private CancellationTokenSource? _captureCts;
    private volatile bool _isCapturing;
    private bool _disposed;

    public ProcessExcludingLoopback(ILogger<ProcessExcludingLoopback> logger)
    {
        _logger = logger;
    }

    public string Id => SourceId;
    public string? CurrentDeviceName => $"ProcessExcludingLoopback(excludePid={Environment.ProcessId})";
    public bool IsCapturing => _isCapturing;

    public event Action<ReadOnlyMemory<byte>>? FrameAvailable;

    public Task StartAsync(int sampleRate, int channels, CancellationToken ct = default) =>
        StartAsync(sampleRate, channels, ProtocolConstants.AudioFrameDurationMs, ct);

    public async Task StartAsync(int sampleRate, int channels, int frameDurationMs, CancellationToken ct = default)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        int normalizedFrameMs = SettingsDocument.NormalizeFrameDurationMs(frameDurationMs);

        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (_isCapturing) return;

            var ready = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var cts = new CancellationTokenSource();
            _captureCts = cts;
            _isCapturing = true;

            var thread = new Thread(() => CaptureThreadProc(sampleRate, channels, normalizedFrameMs, cts.Token, ready))
            {
                IsBackground = true,
                Name = "PhonePeriph-ProcessLoopback",
                Priority = ThreadPriority.Highest
            };
            _captureThread = thread;
            thread.Start();

            await ready.Task.WaitAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            StopInternal();
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        StopInternal();
        _lifecycleGate.Dispose();
    }

    private void StopInternal()
    {
        _isCapturing = false;
        var cts = _captureCts;
        _captureCts = null;
        if (cts is not null)
        {
            cts.Cancel();
            cts.Dispose();
        }

        var thread = _captureThread;
        _captureThread = null;
        if (thread is not null && thread.IsAlive && Thread.CurrentThread != thread)
        {
            thread.Join(TimeSpan.FromSeconds(2));
        }
    }

    private void CaptureThreadProc(int sampleRate, int channels, int frameDurationMs, CancellationToken ct, TaskCompletionSource ready)
    {
        uint pid = (uint)Environment.ProcessId;
        int frameBytes = (sampleRate * frameDurationMs / 1000) * channels * 2;
        byte[] frameAccum = new byte[frameBytes];
        int frameAccumCount = 0;
        byte[] scratch = new byte[Math.Max(frameBytes * 4, 16384)];
        int idleSleepMs = frameDurationMs <= 10 ? 2 : 5;

        IAudioClient? audioClient = null;
        IAudioCaptureClient? captureClient = null;
        bool started = false;

        try
        {
            audioClient = ActivateProcessExcludingClient(pid);

            var fmt = new WAVEFORMATEX
            {
                wFormatTag = 1, // WAVE_FORMAT_PCM
                nChannels = (ushort)channels,
                nSamplesPerSec = (uint)sampleRate,
                wBitsPerSample = 16,
                nBlockAlign = (ushort)(channels * 2),
                nAvgBytesPerSec = (uint)(sampleRate * channels * 2),
                cbSize = 0
            };

            uint streamFlags = AudclntStreamFlagsLoopback |
                               AudclntStreamFlagsAutoconvertPcm |
                               AudclntStreamFlagsSrcDefaultQuality;

            int hr = audioClient.Initialize(
                shareMode: 0, // AUDCLNT_SHAREMODE_SHARED
                streamFlags: streamFlags,
                hnsBufferDuration: 2_000_000, // 200 ms
                hnsPeriodicity: 0,
                pFormat: ref fmt,
                audioSessionGuid: IntPtr.Zero);
            if (hr < 0)
            {
                Marshal.ThrowExceptionForHR(hr);
            }

            Guid iidCapture = new("C8ADBD64-E71E-48a0-A4DE-185C395CD317");
            hr = audioClient.GetService(iidCapture, out object captureObj);
            if (hr < 0)
            {
                Marshal.ThrowExceptionForHR(hr);
            }
            captureClient = (IAudioCaptureClient)captureObj;

            hr = audioClient.Start();
            if (hr < 0)
            {
                Marshal.ThrowExceptionForHR(hr);
            }
            started = true;

            _logger.LogInformation(
                "ProcessExcludingLoopback started: excludePid={Pid} winBuild={Build} target={Rate}Hz/{Ch}ch/PCM16 frameMs={FrameMs}",
                pid,
                Environment.OSVersion.Version,
                sampleRate,
                channels,
                frameDurationMs);
            ready.TrySetResult();

            int bytesPerFrame = channels * 2;
            while (!ct.IsCancellationRequested && _isCapturing)
            {
                bool gotPacket = false;
                while (!ct.IsCancellationRequested && _isCapturing)
                {
                    hr = captureClient.GetNextPacketSize(out uint nextFrames);
                    if (hr < 0 || nextFrames == 0) break;

                    hr = captureClient.GetBuffer(out IntPtr dataPtr, out uint numFrames, out uint flags, out _, out _);
                    if (hr < 0) break;

                    try
                    {
                        if (numFrames > 0)
                        {
                            gotPacket = true;
                            int byteCount = (int)numFrames * bytesPerFrame;
                            bool isSilent = (flags & AudclntBufferFlagsSilent) != 0 || dataPtr == IntPtr.Zero;

                            if (byteCount > scratch.Length)
                            {
                                scratch = new byte[byteCount];
                            }

                            if (isSilent)
                            {
                                Array.Clear(scratch, 0, byteCount);
                            }
                            else
                            {
                                Marshal.Copy(dataPtr, scratch, 0, byteCount);
                            }

                            int offset = 0;
                            while (offset < byteCount)
                            {
                                int needed = frameBytes - frameAccumCount;
                                int toCopy = Math.Min(needed, byteCount - offset);
                                Buffer.BlockCopy(scratch, offset, frameAccum, frameAccumCount, toCopy);
                                frameAccumCount += toCopy;
                                offset += toCopy;

                                if (frameAccumCount == frameBytes)
                                {
                                    var frame = new byte[frameBytes];
                                    Buffer.BlockCopy(frameAccum, 0, frame, 0, frameBytes);
                                    frameAccumCount = 0;
                                    FrameAvailable?.Invoke(frame);
                                }
                            }
                        }
                    }
                    finally
                    {
                        captureClient.ReleaseBuffer(numFrames);
                    }
                }

                if (!gotPacket)
                {
                    Thread.Sleep(idleSleepMs);
                }
            }
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "ProcessExcludingLoopback failed (winBuild={Build})", Environment.OSVersion.Version);
            ready.TrySetException(ex);
        }
        finally
        {
            if (started && audioClient is not null)
            {
                try { audioClient.Stop(); } catch { /* ignore */ }
            }
            if (captureClient is not null && Marshal.IsComObject(captureClient))
            {
                try { Marshal.ReleaseComObject(captureClient); } catch { /* ignore */ }
            }
            if (audioClient is not null && Marshal.IsComObject(audioClient))
            {
                try { Marshal.ReleaseComObject(audioClient); } catch { /* ignore */ }
            }
            _logger.LogInformation("ProcessExcludingLoopback stopped");
        }
    }

    private static IAudioClient ActivateProcessExcludingClient(uint targetPid)
    {
        var activationParams = new AUDIOCLIENT_ACTIVATION_PARAMS
        {
            ActivationType = AUDIOCLIENT_ACTIVATION_TYPE.AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK,
            ProcessLoopbackParams = new PROCESS_LOOPBACK_PARAMS
            {
                TargetProcessId = targetPid,
                ProcessLoopbackMode = PROCESS_LOOPBACK_MODE.PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE
            }
        };

        int cbParams = Marshal.SizeOf<AUDIOCLIENT_ACTIVATION_PARAMS>();
        IntPtr pParams = Marshal.AllocHGlobal(cbParams);
        IntPtr pPropVar = Marshal.AllocHGlobal(24);
        for (int i = 0; i < 24; i++) Marshal.WriteByte(pPropVar, i, 0);

        try
        {
            Marshal.StructureToPtr(activationParams, pParams, false);
            // PROPVARIANT: vt = VT_BLOB (65), blob.cbSize at offset 8, blob.pBlobData at offset 16 (64-bit)
            Marshal.WriteInt16(pPropVar, 0, 65);
            Marshal.WriteInt32(pPropVar, 8, cbParams);
            Marshal.WriteIntPtr(pPropVar, 16, pParams);

            var handler = new ActivationHandler();
            Guid iidAudioClient = new("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2");
            int hr = ActivateAudioInterfaceAsync(
                VirtualAudioDeviceProcessLoopback,
                iidAudioClient,
                pPropVar,
                handler,
                out _);
            if (hr < 0)
            {
                Marshal.ThrowExceptionForHR(hr);
            }

            if (!handler.Wait(5000))
            {
                throw new TimeoutException("ActivateAudioInterfaceAsync timed out for VAD\\Process_Loopback");
            }

            if (handler.ActivateResult < 0)
            {
                Marshal.ThrowExceptionForHR(handler.ActivateResult);
            }

            return (IAudioClient)(handler.ActivatedInterface
                ?? throw new InvalidOperationException("ActivateAudioInterfaceAsync returned null IAudioClient"));
        }
        finally
        {
            Marshal.FreeHGlobal(pParams);
            Marshal.FreeHGlobal(pPropVar);
        }
    }

    private enum AUDIOCLIENT_ACTIVATION_TYPE : uint
    {
        AUDIOCLIENT_ACTIVATION_TYPE_DEFAULT = 0,
        AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK = 1
    }

    private enum PROCESS_LOOPBACK_MODE : uint
    {
        PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE = 0,
        PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE = 1
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_LOOPBACK_PARAMS
    {
        public uint TargetProcessId;
        public PROCESS_LOOPBACK_MODE ProcessLoopbackMode;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct AUDIOCLIENT_ACTIVATION_PARAMS
    {
        public AUDIOCLIENT_ACTIVATION_TYPE ActivationType;
        public PROCESS_LOOPBACK_PARAMS ProcessLoopbackParams;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WAVEFORMATEX
    {
        public ushort wFormatTag;
        public ushort nChannels;
        public uint nSamplesPerSec;
        public uint nAvgBytesPerSec;
        public ushort nBlockAlign;
        public ushort wBitsPerSample;
        public ushort cbSize;
    }

    [ComImport]
    [Guid("94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAgileObject { }

    [ComImport]
    [Guid("72A22D78-CDE4-431d-B8CC-843A71199B6D")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IActivateAudioInterfaceAsyncOperation
    {
        void GetActivateResult([MarshalAs(UnmanagedType.Error)] out int activateResult, [MarshalAs(UnmanagedType.IUnknown)] out object activatedInterface);
    }

    [ComImport]
    [Guid("41D949AB-9862-444A-80F6-C261334DA5EB")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IActivateAudioInterfaceCompletionHandler
    {
        void ActivateCompleted([MarshalAs(UnmanagedType.Interface)] IActivateAudioInterfaceAsyncOperation activateOperation);
    }

    [ComImport]
    [Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioClient
    {
        [PreserveSig]
        int Initialize(int shareMode, uint streamFlags, long hnsBufferDuration, long hnsPeriodicity, ref WAVEFORMATEX pFormat, IntPtr audioSessionGuid);
        [PreserveSig]
        int GetBufferSize(out uint numBufferFrames);
        [PreserveSig]
        int GetStreamLatency(out long phnsLatency);
        [PreserveSig]
        int GetCurrentPadding(out uint numPaddingFrames);
        [PreserveSig]
        int IsFormatSupported(int shareMode, ref WAVEFORMATEX pFormat, out IntPtr ppClosestMatch);
        [PreserveSig]
        int GetMixFormat(out IntPtr ppDeviceFormat);
        [PreserveSig]
        int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
        [PreserveSig]
        int Start();
        [PreserveSig]
        int Stop();
        [PreserveSig]
        int Reset();
        [PreserveSig]
        int SetEventHandle(IntPtr eventHandle);
        [PreserveSig]
        int GetService([MarshalAs(UnmanagedType.LPStruct)] Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
    }

    [ComImport]
    [Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioCaptureClient
    {
        [PreserveSig]
        int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
        [PreserveSig]
        int ReleaseBuffer(uint numFramesRead);
        [PreserveSig]
        int GetNextPacketSize(out uint pNumFramesInNextPacket);
    }

    [DllImport("mmdevapi.dll", ExactSpelling = true)]
    private static extern int ActivateAudioInterfaceAsync(
        [MarshalAs(UnmanagedType.LPWStr)] string deviceInterfacePath,
        [MarshalAs(UnmanagedType.LPStruct)] Guid riid,
        IntPtr activationParams,
        [MarshalAs(UnmanagedType.Interface)] IActivateAudioInterfaceCompletionHandler completionHandler,
        [MarshalAs(UnmanagedType.Interface)] out IActivateAudioInterfaceAsyncOperation activationOperation);

    private sealed class ActivationHandler : IActivateAudioInterfaceCompletionHandler, IAgileObject
    {
        private readonly ManualResetEventSlim _done = new(false);
        public int ActivateResult { get; private set; }
        public object? ActivatedInterface { get; private set; }

        public void ActivateCompleted(IActivateAudioInterfaceAsyncOperation activateOperation)
        {
            try
            {
                activateOperation.GetActivateResult(out int hr, out object iface);
                ActivateResult = hr;
                ActivatedInterface = iface;
            }
            catch (Exception ex)
            {
                ActivateResult = Marshal.GetHRForException(ex);
            }
            finally
            {
                _done.Set();
            }
        }

        public bool Wait(int timeoutMs) => _done.Wait(timeoutMs);
    }
}
