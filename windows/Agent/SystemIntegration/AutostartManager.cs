using Microsoft.Extensions.Logging;
using Microsoft.Win32;

namespace PhonePeriph.Agent.SystemIntegration;

public sealed class AutostartManager
{
    public const string RunKeyPath = @"SOFTWARE\Microsoft\Windows\CurrentVersion\Run";
    public const string ValueName = "PhonePeriphAgent";

    private readonly ILogger<AutostartManager> _logger;

    public AutostartManager(ILogger<AutostartManager> logger)
    {
        _logger = logger;
    }

    public bool IsEnabled()
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
        var value = key?.GetValue(ValueName) as string;
        return !string.IsNullOrWhiteSpace(value);
    }

    public void SetEnabled(bool enabled)
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: true)
                        ?? Registry.CurrentUser.CreateSubKey(RunKeyPath, writable: true);

        if (enabled)
        {
            var exePath = ResolveExecutablePath();
            var command = $"\"{exePath}\"";
            key.SetValue(ValueName, command, RegistryValueKind.String);
            _logger.LogInformation("Autostart enabled (HKCU\\{Key}\\{Value} = {Command})", RunKeyPath, ValueName, command);
        }
        else
        {
            if (key.GetValue(ValueName) is not null)
            {
                key.DeleteValue(ValueName, throwOnMissingValue: false);
            }
            _logger.LogInformation("Autostart disabled (removed HKCU\\{Key}\\{Value})", RunKeyPath, ValueName);
        }
    }

    public bool Toggle()
    {
        var next = !IsEnabled();
        SetEnabled(next);
        return next;
    }

    private static string ResolveExecutablePath()
    {
        var processPath = Environment.ProcessPath;
        if (!string.IsNullOrWhiteSpace(processPath) &&
            !processPath.EndsWith("dotnet.exe", StringComparison.OrdinalIgnoreCase))
        {
            return processPath;
        }

        return Path.Combine(AppContext.BaseDirectory, "PhonePeriph.Agent.exe");
    }
}
