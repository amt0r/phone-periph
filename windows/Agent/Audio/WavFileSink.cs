using Microsoft.Extensions.Logging;
using NAudio.Wave;
using PhonePeriph.Agent.Config;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Disk WAV file implementation of <see cref="IVirtualMicSink"/> so Stage 4 audio streaming
/// can be verified independently of VB-Cable.
/// </summary>
public sealed class WavFileSink : IVirtualMicSink
{
    private readonly AgentPaths _paths;
    private readonly AgentConfigStore _configStore;
    private readonly ILogger<WavFileSink> _logger;
    private readonly object _gate = new();

    private WaveFileWriter? _writer;
    private string? _activePath;

    public WavFileSink(AgentPaths paths, AgentConfigStore configStore, ILogger<WavFileSink> logger)
    {
        _paths = paths;
        _configStore = configStore;
        _logger = logger;
    }

    public string Id => "wav-file";

    public bool IsAvailable() => true;

    public async Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default)
    {
        await CloseAsync(ct).ConfigureAwait(false);

        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        string outputPath = string.IsNullOrWhiteSpace(config.WavSinkOutputPath)
            ? Path.Combine(_paths.AppDataDir, "mic-capture.wav")
            : config.WavSinkOutputPath.Trim();

        string? dir = Path.GetDirectoryName(outputPath);
        if (!string.IsNullOrEmpty(dir))
        {
            Directory.CreateDirectory(dir);
        }

        var writer = new WaveFileWriter(outputPath, new WaveFormat(sampleRate, 16, channels));
        lock (_gate)
        {
            _writer = writer;
            _activePath = outputPath;
        }

        _logger.LogInformation("WavFileSink opened: path='{Path}' format={SampleRate}Hz/{Channels}ch PCM16",
            outputPath, sampleRate, channels);
    }

    public Task WriteAsync(ReadOnlyMemory<byte> pcm16, CancellationToken ct = default)
    {
        lock (_gate)
        {
            if (_writer is null || pcm16.IsEmpty)
            {
                return Task.CompletedTask;
            }

            byte[] bytes = pcm16.ToArray();
            _writer.Write(bytes, 0, bytes.Length);
        }
        return Task.CompletedTask;
    }

    public Task CloseAsync(CancellationToken ct = default)
    {
        WaveFileWriter? writer;
        string? path;
        lock (_gate)
        {
            writer = _writer;
            path = _activePath;
            _writer = null;
            _activePath = null;
        }

        if (writer is not null)
        {
            writer.Flush();
            writer.Dispose();
            _logger.LogInformation("WavFileSink closed: path='{Path}'", path);
        }
        return Task.CompletedTask;
    }
}
