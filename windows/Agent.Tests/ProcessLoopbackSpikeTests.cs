using System.Runtime.InteropServices;
using NAudio.Wave;
using Xunit;
using Xunit.Abstractions;

namespace PhonePeriph.Agent.Tests;

public sealed class ProcessLoopbackSpikeTests
{
    private readonly ITestOutputHelper _output;

    public ProcessLoopbackSpikeTests(ITestOutputHelper output)
    {
        _output = output;
    }

    private const string VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK = @"VAD\Process_Loopback";
    private const uint AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000;
    private const uint AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = 0x80000000;
    private const uint AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000;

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

    [Fact]
    public void Spike_S4_ProcessExcludingLoopback_ActivatesAndCapturesOnThisWindowsBuild()
    {
        var osVer = Environment.OSVersion.Version;
        _output.WriteLine($"Windows OSVersion: {osVer} (PID={Environment.ProcessId})");

        var activationParams = new AUDIOCLIENT_ACTIVATION_PARAMS
        {
            ActivationType = AUDIOCLIENT_ACTIVATION_TYPE.AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK,
            ProcessLoopbackParams = new PROCESS_LOOPBACK_PARAMS
            {
                TargetProcessId = (uint)Environment.ProcessId,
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
            // PROPVARIANT: vt = VT_BLOB (65), blob.cbSize at offset 8, blob.pBlobData at offset 16 (on 64-bit)
            Marshal.WriteInt16(pPropVar, 0, 65); // VT_BLOB
            Marshal.WriteInt32(pPropVar, 8, cbParams);
            Marshal.WriteIntPtr(pPropVar, 16, pParams);

            var handler = new ActivationHandler();
            Guid iidAudioClient = new("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2");
            int hr = ActivateAudioInterfaceAsync(
                VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
                iidAudioClient,
                pPropVar,
                handler,
                out _);
            _output.WriteLine($"ActivateAudioInterfaceAsync hr=0x{hr:X8}");
            Assert.True(hr >= 0, $"ActivateAudioInterfaceAsync failed: 0x{hr:X8}");
            Assert.True(handler.Wait(5000), "Activation timed out");
            _output.WriteLine($"GetActivateResult hr=0x{handler.ActivateResult:X8}");
            Assert.True(handler.ActivateResult >= 0, $"GetActivateResult failed: 0x{handler.ActivateResult:X8}");

            var audioClient = (IAudioClient)handler.ActivatedInterface!;
            var fmt = new WAVEFORMATEX
            {
                wFormatTag = 1, // WAVE_FORMAT_PCM
                nChannels = 2,
                nSamplesPerSec = 48000,
                wBitsPerSample = 16,
                nBlockAlign = 4,
                nAvgBytesPerSec = 48000 * 4,
                cbSize = 0
            };

            uint flags = AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            hr = audioClient.Initialize(0, flags, 2_000_000, 0, ref fmt, IntPtr.Zero);
            _output.WriteLine($"IAudioClient.Initialize(48kHz/2ch/PCM16) hr=0x{hr:X8}");
            Assert.True(hr >= 0, $"IAudioClient.Initialize failed: 0x{hr:X8}");

            Guid iidCapture = new("C8ADBD64-E71E-48a0-A4DE-185C395CD317");
            hr = audioClient.GetService(iidCapture, out object captureObj);
            Assert.True(hr >= 0, $"GetService(IAudioCaptureClient) failed: 0x{hr:X8}");
            var captureClient = (IAudioCaptureClient)captureObj;

            hr = audioClient.Start();
            Assert.True(hr >= 0, $"IAudioClient.Start failed: 0x{hr:X8}");

            // Capture for ~150 ms
            uint totalFrames = 0;
            for (int i = 0; i < 15; i++)
            {
                Thread.Sleep(10);
                while (captureClient.GetNextPacketSize(out uint nextFrames) >= 0 && nextFrames > 0)
                {
                    hr = captureClient.GetBuffer(out _, out uint numFrames, out _, out _, out _);
                    if (hr >= 0)
                    {
                        totalFrames += numFrames;
                        captureClient.ReleaseBuffer(numFrames);
                    }
                }
            }

            audioClient.Stop();
            _output.WriteLine($"Captured totalFrames={totalFrames} in ~150ms");
            Assert.True(totalFrames > 0, "Expected >0 frames captured from process loopback");
        }
        finally
        {
            Marshal.FreeHGlobal(pParams);
            Marshal.FreeHGlobal(pPropVar);
        }
    }
}
