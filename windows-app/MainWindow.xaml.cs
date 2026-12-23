using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using GendevWebcam.Windows.Models;
using GendevWebcam.Windows.Services;

namespace GendevWebcam.Windows;

public partial class MainWindow : Window
{
    private readonly ObservableCollection<DeviceSession> _sessions = new();
    private readonly Dictionary<int, DeviceStreamReceiver> _receivers = new();
    private readonly VirtualCameraBridge _vcam = new();
    private readonly LanDiscoveryService _discovery = new();

    public MainWindow()
    {
        InitializeComponent();

        // Initialize 4 visible baseline slots (architecture supports 8+)
        for (int slot = 1; slot <= 4; slot++)
        {
            var session = new DeviceSession { Slot = slot };
            _sessions.Add(session);
            _receivers[slot] = new DeviceStreamReceiver(session, _vcam, action => Dispatcher.Invoke(action));
        }
        CameraGrid.ItemsSource = _sessions;

        _discovery.PhoneDiscovered += OnPhoneDiscovered;
        _discovery.Start(Environment.MachineName + "-PC", activeSlots: 0, maxSlots: 8);
        DllStatusText.Text = VirtualCameraBridge.FindVirtualCameraDll() is not null
            ? "GendevVirtualCamera.dll ready — click Auto-Register Cams once"
            : "DLL not bundled — use GitHub Release zip for virtual cameras";
        Closed += (_, _) => ShutdownServices();
    }

    private void RegisterVirtualCams_Click(object sender, RoutedEventArgs e)
    {
        var (ok, message) = VirtualCameraBridge.TryRegisterVirtualCameras();
        StatusText.Text = message;
        DllStatusText.Text = ok ? "Gendev Webcam 1–4 registered" : "Registration incomplete";
    }

    private void OnPhoneDiscovered(DiscoveredPhone phone)
    {
        Dispatcher.Invoke(() =>
        {
            var slot = Math.Clamp(phone.Slot, 1, _sessions.Count);
            var session = _sessions[slot - 1];
            bool hostChanged = session.Host != phone.Host || session.TcpPort != phone.TcpPort;

            session.DeviceName = phone.Name;
            session.Host = phone.Host;
            session.TcpPort = phone.TcpPort;
            session.HttpPort = phone.HttpPort;

            if (hostChanged || !session.IsConnected)
            {
                _receivers[slot].Start();
                StatusText.Text = $"Discovered {phone.Name} → {session.VirtualCameraName} ({phone.Host}:{phone.TcpPort})";
            }
        });
    }

    private void ConnectManual_Click(object sender, RoutedEventArgs e)
    {
        var ip = ManualIpBox.Text.Trim();
        int slot = Math.Clamp(ManualSlotBox.SelectedIndex + 1, 1, _sessions.Count);
        if (string.IsNullOrWhiteSpace(ip)) return;

        var session = _sessions[slot - 1];
        session.Host = ip;
        session.TcpPort = 47471;
        session.HttpPort = 47472;
        session.DeviceName = $"Manual Phone {slot}";
        _receivers[slot].Start();
        StatusText.Text = $"Connecting {session.VirtualCameraName} to {ip}:47471…";
    }

    private void UsbBridge_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo("adb", "forward tcp:47471 tcp:47471")
            {
                UseShellExecute = false,
                CreateNoWindow = true
            });
            var session = _sessions[0];
            session.Host = "127.0.0.1";
            session.TcpPort = 47471;
            session.HttpPort = 47472;
            session.DeviceName = "USB Phone 1";
            _receivers[1].Start();
            StatusText.Text = "USB ADB bridge forwarded (127.0.0.1:47471 → Gendev Webcam 1)";
        }
        catch (Exception ex)
        {
            StatusText.Text = $"ADB not found in PATH: {ex.Message}";
        }
    }

    private async void SwitchCamera_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int slot } && _receivers.TryGetValue(slot, out var r))
            await r.SendCommandAsync(new { cmd = "switch_camera" });
    }

    private void Reconnect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int slot } && _receivers.TryGetValue(slot, out var r))
            r.Start();
    }

    private void Disconnect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int slot } && _receivers.TryGetValue(slot, out var r))
            r.Stop();
    }

    private void ShutdownServices()
    {
        foreach (var r in _receivers.Values) r.Dispose();
        _discovery.Dispose();
        _vcam.Dispose();
    }
}
