using System.Text;
using Microsoft.Extensions.Logging;

namespace PhonePeriph.Agent.Logging;

public sealed class RollingFileLoggerProvider : ILoggerProvider
{
    private const long MaxFileSizeBytes = 5 * 1024 * 1024; // 5 MiB
    private const int MaxRetainedFiles = 14;

    private readonly string _logsDir;
    private readonly LogBuffer _buffer;
    private readonly object _writeLock = new();
    private StreamWriter? _writer;
    private string? _currentDateStamp;
    private int _currentPartIndex;
    private string? _currentFilePath;
    private bool _disposed;

    public RollingFileLoggerProvider(string logsDir, LogBuffer buffer)
    {
        _logsDir = logsDir;
        _buffer = buffer;
        Directory.CreateDirectory(_logsDir);
    }

    public ILogger CreateLogger(string categoryName) => new CategoryLogger(categoryName, this);

    internal void WriteLog(LogLevel level, string category, EventId eventId, string message, Exception? exception)
    {
        var timestamp = DateTimeOffset.Now.ToString("yyyy-MM-dd HH:mm:ss.fff");
        var shortCategory = ShortenCategory(category);
        var line = $"{timestamp} [{FormatLevel(level)}] [{shortCategory}] {message}";
        if (exception is not null)
        {
            line = $"{line}{Environment.NewLine}{exception}";
        }

        _buffer.Append(line);

        lock (_writeLock)
        {
            if (_disposed) return;

            try
            {
                EnsureWriter();
                _writer!.WriteLine(line);
                _writer.Flush();
            }
            catch
            {
                // Never crash the app due to a file logging error.
            }
        }
    }

    private void EnsureWriter()
    {
        var today = DateTime.Now.ToString("yyyy-MM-dd");
        bool needsRoll = _writer is null || _currentDateStamp != today;

        if (!needsRoll && _currentFilePath is not null && File.Exists(_currentFilePath))
        {
            var length = new FileInfo(_currentFilePath).Length;
            if (length >= MaxFileSizeBytes)
            {
                needsRoll = true;
                _currentPartIndex++;
            }
        }
        else if (_currentDateStamp != today)
        {
            _currentDateStamp = today;
            _currentPartIndex = 0;
        }

        if (!needsRoll) return;

        _writer?.Dispose();
        _currentFilePath = ResolveNextFilePath(today, ref _currentPartIndex);
        var stream = new FileStream(_currentFilePath, FileMode.Append, FileAccess.Write, FileShare.ReadWrite);
        _writer = new StreamWriter(stream, new UTF8Encoding(encoderShouldEmitUTF8Identifier: false));

        PruneOldLogs();
    }

    private string ResolveNextFilePath(string dateStamp, ref int partIndex)
    {
        while (true)
        {
            var suffix = partIndex == 0 ? string.Empty : $".{partIndex}";
            var candidate = Path.Combine(_logsDir, $"agent-{dateStamp}{suffix}.log");
            if (!File.Exists(candidate) || new FileInfo(candidate).Length < MaxFileSizeBytes)
            {
                return candidate;
            }
            partIndex++;
        }
    }

    private void PruneOldLogs()
    {
        try
        {
            var files = new DirectoryInfo(_logsDir)
                .GetFiles("agent-*.log")
                .OrderByDescending(f => f.LastWriteTimeUtc)
                .Skip(MaxRetainedFiles)
                .ToList();

            foreach (var old in files)
            {
                old.Delete();
            }
        }
        catch
        {
            // Ignore cleanup errors.
        }
    }

    private static string ShortenCategory(string category)
    {
        var lastDot = category.LastIndexOf('.');
        return lastDot >= 0 && lastDot < category.Length - 1 ? category[(lastDot + 1)..] : category;
    }

    private static string FormatLevel(LogLevel level) => level switch
    {
        LogLevel.Trace => "TRC",
        LogLevel.Debug => "DBG",
        LogLevel.Information => "INF",
        LogLevel.Warning => "WRN",
        LogLevel.Error => "ERR",
        LogLevel.Critical => "CRT",
        _ => "LOG"
    };

    public void Dispose()
    {
        lock (_writeLock)
        {
            if (_disposed) return;
            _disposed = true;
            _writer?.Dispose();
            _writer = null;
        }
    }

    private sealed class CategoryLogger : ILogger
    {
        private readonly string _category;
        private readonly RollingFileLoggerProvider _provider;

        public CategoryLogger(string category, RollingFileLoggerProvider provider)
        {
            _category = category;
            _provider = provider;
        }

        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel) => logLevel != LogLevel.None;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
            if (!IsEnabled(logLevel)) return;
            var message = formatter(state, exception);
            _provider.WriteLog(logLevel, _category, eventId, message, exception);
        }
    }
}
