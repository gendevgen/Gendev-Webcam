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
    private readonly PcTcpServer _tcpServer;

    public MainWindow()
    {
        InitializeComponent();

        // Initialize 4 visible baseline slots (CLSIDs reserved for up to 8)
        for (int slot = 1; slot <= 4; slot++)
        {
            var session = new DeviceSession { Slot = slot };
            _sessions.Add(session);
            _receivers[slot] = new DeviceStreamReceiver(session, _vcam, action => Dispatcher.Invoke(action));
        }
        CameraGrid.ItemsSource = _sessions;

        // Start inbound TCP server on 0.0.0.0:47471 FIRST (iVCam-style: phones connect immediately!)
        _tcpServer = new PcTcpServer(
            _sessions,
            _vcam,
            action => Dispatcher.Invoke(action),
            msg => Dispatcher.Invoke(() => StatusText.Text = msg));
        _tcpServer.SlotConnected += slot => Dispatcher.Invoke(() =>
        {
            if (_receivers.TryGetValue(slot, out var r)) r.Stop();
        });
        _tcpServer.Start();

        var ips = string.Join(" / ", PcTcpServer.GetLocalIpv4Addresses());
        StatusText.Text = $"PC Ready — Open APK on Wi-Fi for instant auto-connect ({ips}:47471)";

        _discovery.PhoneDiscovered += OnPhoneDiscovered;
        _discovery.Start(Environment.MachineName + "-PC", () => _tcpServer.ActiveSlotCount, maxSlots: 8);
        RefreshVirtualCamStatus();
        Closed += (_, _) => ShutdownServices();
    }

    private void RefreshVirtualCamStatus()
    {
        if (VirtualCameraBridge.AreVirtualCamerasRegistered())
        {
            DllStatusText.Text = "Gendev Webcam 1–4 registered (ready for Zoom / Meet / OBS)";
            RegisterCamBtn.Content = "Re-Register Cams";
        }
        else if (VirtualCameraBridge.FindVirtualCameraDll() is not null)
        {
            DllStatusText.Text = "DLL bundled — click Auto-Register Cams once";
            RegisterCamBtn.Content = "Auto-Register Cams";
        }
        else
        {
            DllStatusText.Text = "DLL not found — install using GendevWebcam-Setup.exe";
        }
    }

    private void RegisterVirtualCams_Click(object sender, RoutedEventArgs e)
    {
        var (_, message) = VirtualCameraBridge.TryRegisterVirtualCameras();
        StatusText.Text = message;
        RefreshVirtualCamStatus();
    }

    private void OpenVcamLog_Click(object sender, RoutedEventArgs e)
    {
        var logPath = VirtualCameraBridge.GetLogPath();
        if (!System.IO.File.Exists(logPath))
        {
            StatusText.Text = $"No log yet at {logPath} — select Gendev Webcam 1 in Zoom first.";
            return;
        }
        try
        {
            Process.Start(new ProcessStartInfo("notepad.exe", $"\"{logPath}\"") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            StatusText.Text = $"Cannot open log: {ex.Message}";
        }
    }

    private void OnPhoneDiscovered(DiscoveredPhone phone)
    {
        Dispatcher.Invoke(() =>
        {
            var slot = Math.Clamp(phone.Slot, 1, _sessions.Count);
            var session = _sessions[slot - 1];
            // If phone already pushed into our inbound TCP server, NEVER open a duplicate outbound socket
            if (_tcpServer.HasActiveSlot(slot) || (session.IsConnected && session.Host == phone.Host)) return;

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
            foreach (var port in new[] { 47471, 47472 })
            {
                Process.Start(new ProcessStartInfo("adb", $"forward tcp:{port} tcp:{port}")
                {
                    UseShellExecute = false,
                    CreateNoWindow = true
                })?.WaitForExit(3000);
            }
            var session = _sessions[0];
            session.Host = "127.0.0.1";
            session.TcpPort = 47471;
            session.HttpPort = 47472;
            session.DeviceName = "USB Phone 1";
            _receivers[1].Start();
            StatusText.Text = "USB ADB bridge forwarded (47471 + 47472 → Gendev Webcam 1)";
        }
        catch (Exception ex)
        {
            StatusText.Text = $"ADB not found in PATH: {ex.Message}";
        }
    }

    private async void SwitchCamera_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int slot })
        {
            await _tcpServer.SendCommandToSlotAsync(slot, new { cmd = "switch_camera" });
            if (_receivers.TryGetValue(slot, out var r))
                await r.SendCommandAsync(new { cmd = "switch_camera" });
        }
    }

    private void Reconnect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int slot } && _receivers.TryGetValue(slot, out var r))
            r.Start();
    }

    private void Disconnect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int slot })
        {
            _tcpServer.DisconnectSlot(slot);
            if (_receivers.TryGetValue(slot, out var r)) r.Stop();
        }
    }

    private void ShutdownServices()
    {
        _tcpServer.Dispose();
        foreach (var r in _receivers.Values) r.Dispose();
        _discovery.Dispose();
        _vcam.Dispose();
    }
}
