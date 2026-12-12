using System.Runtime.InteropServices;
using System.Text;

namespace PhonePeriph.Agent.Input;

public sealed record ForegroundWindowInfo(
    IntPtr Hwnd,
    uint ProcessId,
    string WindowTitle,
    bool IsElevated,
    string Reason);

public interface IForegroundElevationChecker
{
    ForegroundWindowInfo? CheckForegroundWindow();
}

/// <summary>
/// Inspects the current Windows foreground window's process token elevation to detect when UIPI
/// blocks <c>SendInput</c> from an un-elevated agent into an elevated window.
/// </summary>
public sealed class ForegroundElevationChecker : IForegroundElevationChecker
{
    private const uint ProcessQueryLimitedInformation = 0x1000;
    private const uint TokenQuery = 0x0008;
    private const int TokenElevationInfoClass = 20;
    private const int ErrorAccessDenied = 5;

    private readonly bool _selfIsElevated;

    public ForegroundElevationChecker()
    {
        _selfIsElevated = CheckSelfElevated();
    }

    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowTextW(IntPtr hWnd, StringBuilder lpString, int nMaxCount);

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr OpenProcess(uint dwDesiredAccess, [MarshalAs(UnmanagedType.Bool)] bool bInheritHandle, uint dwProcessId);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CloseHandle(IntPtr hObject);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool OpenProcessToken(IntPtr processHandle, uint desiredAccess, out IntPtr tokenHandle);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetTokenInformation(
        IntPtr tokenHandle,
        int tokenInformationClass,
        out TOKEN_ELEVATION tokenInformation,
        int tokenInformationLength,
        out int returnLength);

    [StructLayout(LayoutKind.Sequential)]
    private struct TOKEN_ELEVATION
    {
        public uint TokenIsElevated;
    }

    public ForegroundWindowInfo? CheckForegroundWindow()
    {
        IntPtr hwnd = GetForegroundWindow();
        if (hwnd == IntPtr.Zero) return null;

        _ = GetWindowThreadProcessId(hwnd, out uint pid);
        if (pid == 0) return null;

        string title = ReadWindowTitle(hwnd);
        if (_selfIsElevated)
        {
            return new ForegroundWindowInfo(hwnd, pid, title, IsElevated: false, Reason: "agent_elevated");
        }

        IntPtr hProcess = OpenProcess(ProcessQueryLimitedInformation, bInheritHandle: false, pid);
        if (hProcess == IntPtr.Zero)
        {
            int err = Marshal.GetLastWin32Error();
            if (err == ErrorAccessDenied)
            {
                return new ForegroundWindowInfo(
                    hwnd,
                    pid,
                    title,
                    IsElevated: true,
                    Reason: "OpenProcess ACCESS_DENIED (higher integrity / UIPI)");
            }
            return new ForegroundWindowInfo(hwnd, pid, title, IsElevated: false, Reason: $"OpenProcess err={err}");
        }

        try
        {
            if (!OpenProcessToken(hProcess, TokenQuery, out IntPtr hToken))
            {
                int err = Marshal.GetLastWin32Error();
                if (err == ErrorAccessDenied)
                {
                    return new ForegroundWindowInfo(
                        hwnd,
                        pid,
                        title,
                        IsElevated: true,
                        Reason: "OpenProcessToken ACCESS_DENIED (elevated / UIPI)");
                }
                return new ForegroundWindowInfo(hwnd, pid, title, IsElevated: false, Reason: $"OpenProcessToken err={err}");
            }

            try
            {
                if (!GetTokenInformation(
                        hToken,
                        TokenElevationInfoClass,
                        out TOKEN_ELEVATION elevation,
                        Marshal.SizeOf<TOKEN_ELEVATION>(),
                        out _))
                {
                    int err = Marshal.GetLastWin32Error();
                    return new ForegroundWindowInfo(hwnd, pid, title, IsElevated: false, Reason: $"GetTokenInformation err={err}");
                }

                bool isElevated = elevation.TokenIsElevated != 0;
                return new ForegroundWindowInfo(
                    hwnd,
                    pid,
                    title,
                    IsElevated: isElevated,
                    Reason: isElevated ? "TokenElevation=1" : "standard");
            }
            finally
            {
                CloseHandle(hToken);
            }
        }
        finally
        {
            CloseHandle(hProcess);
        }
    }

    private static string ReadWindowTitle(IntPtr hwnd)
    {
        var sb = new StringBuilder(256);
        int len = GetWindowTextW(hwnd, sb, sb.Capacity);
        return len > 0 ? sb.ToString(0, len) : string.Empty;
    }

    private static bool CheckSelfElevated()
    {
        if (!OpenProcessToken(GetCurrentProcess(), TokenQuery, out IntPtr hToken))
        {
            return false;
        }
        try
        {
            if (!GetTokenInformation(
                    hToken,
                    TokenElevationInfoClass,
                    out TOKEN_ELEVATION elevation,
                    Marshal.SizeOf<TOKEN_ELEVATION>(),
                    out _))
            {
                return false;
            }
            return elevation.TokenIsElevated != 0;
        }
        finally
        {
            CloseHandle(hToken);
        }
    }
}
