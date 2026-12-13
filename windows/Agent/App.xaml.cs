using System.Windows;
using Wpf.Ui.Appearance;

namespace PhonePeriph.Agent;

public partial class App : Application
{
    public void ApplySystemThemeOnStartup()
    {
        ApplicationThemeManager.ApplySystemTheme();
    }
}
