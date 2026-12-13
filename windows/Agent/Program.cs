using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Input;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.SystemIntegration;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Agent.UI;

namespace PhonePeriph.Agent;

internal static class Program
{
    private const string SingleInstanceMutexName = @"Local\PhonePeriph.PcAgent.SingleInstance";

    [STAThread]
    private static void Main(string[] args)
    {
        using var singleInstanceMutex = new Mutex(initiallyOwned: true, SingleInstanceMutexName, out bool createdNew);
        if (!createdNew)
        {
            return;
        }

        var paths = new AgentPaths();
        var logBuffer = new LogBuffer(capacity: 2000);
        using var fileLoggerProvider = new RollingFileLoggerProvider(paths.LogsDir, logBuffer);

        var builder = Host.CreateApplicationBuilder(args);
        builder.Logging.ClearProviders();
        builder.Logging.SetMinimumLevel(LogLevel.Debug);
        builder.Logging.AddProvider(fileLoggerProvider);

        ConfigureServices(builder.Services, paths, logBuffer);

        using var host = builder.Build();
        host.Start();

        try
        {
            var app = new App();
            app.InitializeComponent();
            app.ApplySystemThemeOnStartup();

            using var trayService = host.Services.GetRequiredService<TrayService>();
            app.Dispatcher.BeginInvoke(() => _ = trayService.InitializeOnStartupAsync());
            app.Run();
        }
        catch (Exception ex)
        {
            var startupLogger = host.Services.GetRequiredService<ILoggerFactory>().CreateLogger("Startup");
            startupLogger.LogCritical(ex, "Unhandled exception during PhonePeriph Agent startup/runtime");
            throw;
        }
        finally
        {
            host.StopAsync(TimeSpan.FromSeconds(5)).GetAwaiter().GetResult();
        }
    }

    internal static void ConfigureServices(IServiceCollection services, AgentPaths paths, LogBuffer logBuffer)
    {
        services.AddSingleton(paths);
        services.AddSingleton(logBuffer);

        services.AddSingleton<AgentConfigStore>();
        services.AddSingleton<ISettingsStore>(sp => sp.GetRequiredService<AgentConfigStore>());
        services.AddSingleton<AutostartManager>();
        services.AddSingleton<TlsCertificateManager>();

        services.AddSingleton<Func<ITransport>>(_ => () => new TcpTransport());
        services.AddSingleton<INetworkChangeMonitor, SystemNetworkChangeMonitor>();
        services.AddSingleton<PcMdnsAdvertiser>();
        services.AddSingleton<IEndpointResolver, UsbTetherResolver>();
        services.AddSingleton<IEndpointResolver, LastKnownResolver>();
        services.AddSingleton<IEndpointResolver, MdnsResolver>();
        services.AddSingleton<ISession, LocalStubSession>();
        services.AddSingleton<IVirtualMicSink, VbCableSink>();
        services.AddSingleton<IVirtualMicSink, WavFileSink>();
        services.AddSingleton<ILoopbackSource, ProcessExcludingLoopback>();
        services.AddSingleton<ILoopbackSource, WasapiLoopbackSource>();
        services.AddSingleton<IPhoneAudioRenderSink, WasapiDefaultRenderSink>();
        services.AddSingleton<MicFeature>();
        services.AddSingleton<IFeature>(sp => sp.GetRequiredService<MicFeature>());
        services.AddSingleton(sp => new PcAudioFeature(
            sp.GetServices<ILoopbackSource>(),
            sp.GetRequiredService<ILogger<PcAudioFeature>>()));
        services.AddSingleton<IFeature>(sp => sp.GetRequiredService<PcAudioFeature>());
        services.AddSingleton<PhoneAudioFeature>();
        services.AddSingleton<IFeature>(sp => sp.GetRequiredService<PhoneAudioFeature>());
        services.AddSingleton<IInputInjector, Win32InputInjector>();
        services.AddSingleton<IForegroundElevationChecker, ForegroundElevationChecker>();
        services.AddSingleton<IFeature, MouseFeature>();
        services.AddSingleton<IFeature, KeyboardFeature>();
        services.AddSingleton<IFeature, EchoFeature>();
        services.AddSingleton<IFeatureRegistry, FeatureRegistry>();
        services.AddSingleton<FeatureOrchestrator>();
        services.AddSingleton<ConnectionManager>();

        services.AddHostedService<AgentHostedService>();
        services.AddSingleton<QrPairingWindow>();
        services.AddSingleton<SettingsWindow>();
        services.AddSingleton<MainWindow>();
        services.AddSingleton<TrayService>();
    }
}
