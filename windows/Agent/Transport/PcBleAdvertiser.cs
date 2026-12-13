using System.Text;
using Microsoft.Extensions.Logging;
using PhonePeriph.Protocol;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Storage.Streams;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Advertises a lightweight connectable GATT presence service (<see cref="ProtocolConstants.BlePresenceServiceUuid"/>)
/// with a read-only identifying characteristic while the PC Agent is listening, allowing Android's
/// <c>CompanionDeviceManager</c> to detect PC presence via <c>GattServiceProvider</c> without using extra
/// non-connectable manufacturer slots.
/// </summary>
public sealed class PcBleAdvertiser : IDisposable
{
    private static readonly Guid BlePresenceCharacteristicUuid =
        Guid.Parse("7b8f4c10-9a2e-4f3b-8c1d-5e6a7b8c9d02");

    private readonly ILogger<PcBleAdvertiser> _logger;
    private readonly object _gate = new();

    private GattServiceProvider? _provider;
    private GattLocalCharacteristic? _characteristic;
    private bool _disposed;

    public PcBleAdvertiser(ILogger<PcBleAdvertiser> logger)
    {
        _logger = logger;
    }

    public bool IsAdvertising { get; private set; }
    public string StatusSummary { get; private set; } = "Off";
    public event Action<string>? StatusChanged;

    public async Task StartAsync(string deviceName, CancellationToken ct = default)
    {
        try
        {
            var adapter = await BluetoothAdapter.GetDefaultAsync().AsTask(ct).ConfigureAwait(false);
            if (adapter is null)
            {
                UpdateStatus("No Bluetooth adapter");
                _logger.LogWarning("BLE presence disabled: no default Bluetooth adapter found");
                return;
            }

            string mac = FormatBluetoothAddress(adapter.BluetoothAddress);
            _logger.LogInformation(
                "Bluetooth adapter: mac={Mac} isLowEnergy={Le} isPeripheralRole={Periph} isExtAdv={ExtAdv} maxAdvLen={MaxLen}",
                mac,
                adapter.IsLowEnergySupported,
                adapter.IsPeripheralRoleSupported,
                adapter.IsExtendedAdvertisingSupported,
                adapter.MaxAdvertisementDataLength);

            if (!adapter.IsLowEnergySupported || !adapter.IsPeripheralRoleSupported)
            {
                UpdateStatus("BLE peripheral unsupported");
                _logger.LogWarning(
                    "BLE presence disabled: adapter mac={Mac} does not support BLE peripheral role",
                    mac);
                return;
            }

            Stop();

            var providerResult = await GattServiceProvider.CreateAsync(ProtocolConstants.BlePresenceServiceUuid)
                .AsTask(ct)
                .ConfigureAwait(false);
            if (providerResult.Error != BluetoothError.Success || providerResult.ServiceProvider is null)
            {
                UpdateStatus($"InitError ({providerResult.Error})");
                _logger.LogWarning(
                    "GattServiceProvider.CreateAsync({Uuid}) failed: error={Error}",
                    ProtocolConstants.BlePresenceServiceUuid,
                    providerResult.Error);
                return;
            }

            var provider = providerResult.ServiceProvider;
            using var writer = new DataWriter();
            writer.WriteBytes(Encoding.UTF8.GetBytes(ProtocolConstants.BlePresencePayload));

            var charParams = new GattLocalCharacteristicParameters
            {
                CharacteristicProperties = GattCharacteristicProperties.Read,
                ReadProtectionLevel = GattProtectionLevel.Plain,
                StaticValue = writer.DetachBuffer(),
                UserDescription = "PhonePeriph PC Presence"
            };

            var charResult = await provider.Service
                .CreateCharacteristicAsync(BlePresenceCharacteristicUuid, charParams)
                .AsTask(ct)
                .ConfigureAwait(false);
            if (charResult.Error != BluetoothError.Success || charResult.Characteristic is null)
            {
                UpdateStatus($"CharError ({charResult.Error})");
                _logger.LogWarning(
                    "CreateCharacteristicAsync({Uuid}) failed: error={Error}",
                    BlePresenceCharacteristicUuid,
                    charResult.Error);
                return;
            }

            provider.AdvertisementStatusChanged += OnAdvertisementStatusChanged;

            lock (_gate)
            {
                if (_disposed || ct.IsCancellationRequested)
                {
                    provider.AdvertisementStatusChanged -= OnAdvertisementStatusChanged;
                    return;
                }
                _provider = provider;
                _characteristic = charResult.Characteristic;
            }

            var advParams = new GattServiceProviderAdvertisingParameters
            {
                IsDiscoverable = true,
                IsConnectable = true
            };
            provider.StartAdvertising(advParams);

            IsAdvertising = provider.AdvertisementStatus is
                GattServiceProviderAdvertisementStatus.Started or
                GattServiceProviderAdvertisementStatus.StartedWithoutAllAdvertisementData;
            UpdateStatus(IsAdvertising ? "Advertising" : provider.AdvertisementStatus.ToString());
            _logger.LogInformation(
                "BLE GattServiceProvider presence started (serviceUuid={Uuid}, charUuid={CharUuid}, advStatus={Status}, pcName={Name})",
                ProtocolConstants.BlePresenceServiceUuid,
                BlePresenceCharacteristicUuid,
                provider.AdvertisementStatus,
                deviceName);
        }
        catch (OperationCanceledException)
        {
            // normal shutdown
        }
        catch (Exception ex)
        {
            UpdateStatus($"Error ({ex.GetType().Name})");
            _logger.LogWarning(ex, "Failed starting BLE GattServiceProvider advertisement (non-fatal)");
        }
    }

    public void Stop()
    {
        GattServiceProvider? provider;
        lock (_gate)
        {
            provider = _provider;
            _provider = null;
            _characteristic = null;
        }

        if (provider is not null)
        {
            provider.AdvertisementStatusChanged -= OnAdvertisementStatusChanged;
            try
            {
                if (provider.AdvertisementStatus is
                    GattServiceProviderAdvertisementStatus.Started or
                    GattServiceProviderAdvertisementStatus.StartedWithoutAllAdvertisementData)
                {
                    provider.StopAdvertising();
                }
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Error stopping GattServiceProvider advertisement");
            }
        }

        if (IsAdvertising || StatusSummary != "Off")
        {
            IsAdvertising = false;
            UpdateStatus("Off");
        }
    }

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed) return;
            _disposed = true;
        }
        Stop();
    }

    private void OnAdvertisementStatusChanged(
        GattServiceProvider sender,
        GattServiceProviderAdvertisementStatusChangedEventArgs args)
    {
        _logger.LogInformation(
            "BLE GattServiceProvider status: {Status} (error={Error})",
            args.Status,
            args.Error);

        switch (args.Status)
        {
            case GattServiceProviderAdvertisementStatus.Started:
            case GattServiceProviderAdvertisementStatus.StartedWithoutAllAdvertisementData:
                IsAdvertising = true;
                UpdateStatus(args.Status == GattServiceProviderAdvertisementStatus.Started
                    ? "Advertising"
                    : "Advertising (partial)");
                break;

            case GattServiceProviderAdvertisementStatus.Stopped:
                IsAdvertising = false;
                UpdateStatus("Off");
                break;

            case GattServiceProviderAdvertisementStatus.Aborted:
                IsAdvertising = false;
                UpdateStatus($"Aborted ({args.Error})");
                break;
        }
    }

    private void UpdateStatus(string summary)
    {
        StatusSummary = summary;
        StatusChanged?.Invoke(summary);
    }

    private static string FormatBluetoothAddress(ulong address)
    {
        byte[] bytes = BitConverter.GetBytes(address);
        return $"{bytes[5]:X2}:{bytes[4]:X2}:{bytes[3]:X2}:{bytes[2]:X2}:{bytes[1]:X2}:{bytes[0]:X2}";
    }
}
