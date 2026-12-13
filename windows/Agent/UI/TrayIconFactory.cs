using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using Microsoft.Win32;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent.UI;

public enum TrayBadgeState
{
    Idle,
    Connecting,
    Authenticating,
    Connected,
    NeedsPhoneAction,
    Reconnecting
}

public static class TrayIconFactory
{
    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool DestroyIcon(IntPtr hIcon);

    public static bool IsTaskbarLightTheme()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            object? value = key?.GetValue("SystemUsesLightTheme");
            return value is int intVal && intVal != 0;
        }
        catch
        {
            return false;
        }
    }

    public static TrayBadgeState ResolveBadgeState(ConnectionState connectionState, bool needsPhoneAction)
    {
        if (needsPhoneAction && connectionState == ConnectionState.Connected)
        {
            return TrayBadgeState.NeedsPhoneAction;
        }

        return connectionState switch
        {
            ConnectionState.Idle => TrayBadgeState.Idle,
            ConnectionState.Connecting => TrayBadgeState.Connecting,
            ConnectionState.Authenticating => TrayBadgeState.Authenticating,
            ConnectionState.Connected => TrayBadgeState.Connected,
            ConnectionState.Reconnecting => TrayBadgeState.Reconnecting,
            _ => TrayBadgeState.Idle
        };
    }

    public static Dictionary<TrayBadgeState, Icon> CreateStateIconSet(bool lightTaskbar)
    {
        var dict = new Dictionary<TrayBadgeState, Icon>();
        foreach (TrayBadgeState state in Enum.GetValues<TrayBadgeState>())
        {
            dict[state] = CreateTrayIcon(state, lightTaskbar);
        }
        return dict;
    }

    public static void DisposeIconSet(Dictionary<TrayBadgeState, Icon> icons)
    {
        foreach (Icon icon in icons.Values)
        {
            IntPtr handle = icon.Handle;
            icon.Dispose();
            DestroyIcon(handle);
        }
        icons.Clear();
    }

    public static Icon CreateTrayIcon(TrayBadgeState state, bool lightTaskbar)
    {
        const int size = 32;
        using var bmp = new Bitmap(size, size, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
        using var g = Graphics.FromImage(bmp);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        g.Clear(Color.Transparent);

        Color glyphColor = lightTaskbar
            ? Color.FromArgb(245, 30, 41, 59)
            : Color.FromArgb(245, 248, 250, 252);

        Color outlineContrast = lightTaskbar
            ? Color.FromArgb(220, 248, 250, 252)
            : Color.FromArgb(220, 15, 23, 42);

        // Phone silhouette (left side)
        using var phoneOuter = CreateRoundedRect(3.5f, 3.5f, 13.0f, 23.0f, 2.8f);
        using var phoneInner = CreateRoundedRect(5.8f, 6.4f, 8.4f, 16.0f, 0.9f);
        using var phonePath = new GraphicsPath(FillMode.Alternate);
        phonePath.AddPath(phoneOuter, false);
        phonePath.AddPath(phoneInner, false);

        using var glyphBrush = new SolidBrush(glyphColor);
        g.FillPath(glyphBrush, phonePath);

        // Inner audio dot
        g.FillEllipse(glyphBrush, 8.7f, 12.6f, 2.6f, 2.6f);

        // Wireless/audio waves
        using var wavePen = new Pen(glyphColor, 2.3f)
        {
            StartCap = LineCap.Round,
            EndCap = LineCap.Round
        };
        g.DrawArc(wavePen, 12.8f, 9.2f, 10.6f, 10.6f, -44f, 88f);
        g.DrawArc(wavePen, 10.2f, 5.2f, 18.4f, 18.4f, -42f, 84f);

        // Bottom-right status dot
        Color dotColor = state switch
        {
            TrayBadgeState.Idle => Color.FromArgb(255, 148, 163, 184),
            TrayBadgeState.Connecting => Color.FromArgb(255, 245, 158, 11),
            TrayBadgeState.Authenticating => Color.FromArgb(255, 56, 189, 248),
            TrayBadgeState.Connected => Color.FromArgb(255, 34, 197, 94),
            TrayBadgeState.NeedsPhoneAction => Color.FromArgb(255, 245, 158, 11),
            TrayBadgeState.Reconnecting => Color.FromArgb(255, 239, 68, 68),
            _ => Color.Gray
        };

        const float dotSize = 10.0f;
        const float dotX = size - dotSize - 1.5f;
        const float dotY = size - dotSize - 1.5f;

        using var ringBrush = new SolidBrush(outlineContrast);
        g.FillEllipse(ringBrush, dotX - 1.6f, dotY - 1.6f, dotSize + 3.2f, dotSize + 3.2f);

        using var dotBrush = new SolidBrush(dotColor);
        g.FillEllipse(dotBrush, dotX, dotY, dotSize, dotSize);

        IntPtr hIcon = bmp.GetHicon();
        return Icon.FromHandle(hIcon);
    }

    private static GraphicsPath CreateRoundedRect(float x, float y, float w, float h, float r)
    {
        var path = new GraphicsPath();
        float d = r * 2f;
        path.AddArc(x, y, d, d, 180, 90);
        path.AddArc(x + w - d, y, d, d, 270, 90);
        path.AddArc(x + w - d, y + h - d, d, d, 0, 90);
        path.AddArc(x, y + h - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }
}
