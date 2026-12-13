using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Wpf.Ui.Appearance;

namespace PhonePeriph.Agent.UI;

internal static class BadgeStyleHelper
{
    public static void ApplyBadge(Border pill, TextBlock label, string text, WindowsFeatureTone tone)
    {
        label.Text = text;
        bool dark = ApplicationThemeManager.GetAppTheme() == ApplicationTheme.Dark;

        (Color bg, Color fg) = (tone, dark) switch
        {
            (WindowsFeatureTone.Active, false) => (Color.FromRgb(0xD6, 0xF5, 0xDF), Color.FromRgb(0x0E, 0x5B, 0x2C)),
            (WindowsFeatureTone.Active, true) => (Color.FromRgb(0x13, 0x45, 0x28), Color.FromRgb(0x7D, 0xDA, 0x9C)),

            (WindowsFeatureTone.Info, false) => (Color.FromRgb(0xD9, 0xEC, 0xFA), Color.FromRgb(0x0B, 0x4E, 0x7A)),
            (WindowsFeatureTone.Info, true) => (Color.FromRgb(0x11, 0x3A, 0x56), Color.FromRgb(0x7C, 0xC8, 0xFA)),

            (WindowsFeatureTone.Warning, false) => (Color.FromRgb(0xFF, 0xE8, 0xC7), Color.FromRgb(0x7C, 0x47, 0x00)),
            (WindowsFeatureTone.Warning, true) => (Color.FromRgb(0x4D, 0x2E, 0x05), Color.FromRgb(0xFF, 0xC2, 0x66)),

            (WindowsFeatureTone.Error, false) => (Color.FromRgb(0xFD, 0xDD, 0xDC), Color.FromRgb(0x8C, 0x1D, 0x18)),
            (WindowsFeatureTone.Error, true) => (Color.FromRgb(0x54, 0x1B, 0x1A), Color.FromRgb(0xF6, 0x9A, 0x95)),

            (_, false) => (Color.FromRgb(0xEA, 0xED, 0xF2), Color.FromRgb(0x47, 0x55, 0x69)),
            (_, true) => (Color.FromRgb(0x2B, 0x31, 0x3B), Color.FromRgb(0xB6, 0xC2, 0xD2))
        };

        pill.Background = new SolidColorBrush(bg);
        label.Foreground = new SolidColorBrush(fg);
    }

    public static Brush GetDotBrush(WindowsFeatureTone tone)
    {
        Color color = tone switch
        {
            WindowsFeatureTone.Active => Color.FromRgb(0x22, 0xC5, 0x5E),
            WindowsFeatureTone.Info => Color.FromRgb(0x38, 0xBD, 0xF8),
            WindowsFeatureTone.Warning => Color.FromRgb(0xF5, 0x9E, 0x0B),
            WindowsFeatureTone.Error => Color.FromRgb(0xEF, 0x44, 0x44),
            _ => Color.FromRgb(0x94, 0xA3, 0xB8)
        };
        return new SolidColorBrush(color);
    }
}
