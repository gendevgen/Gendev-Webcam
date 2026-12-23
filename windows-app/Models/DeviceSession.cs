using System.ComponentModel;
using System.Runtime.CompilerServices;
using System.Windows.Media.Imaging;

namespace GendevWebcam.Windows.Models;

public class DeviceSession : INotifyPropertyChanged
{
    private string _deviceName = "Waiting…";
    private string _host = "";
    private int _tcpPort = 47471;
    private int _httpPort = 47472;
    private string _status = "Standby";
    private bool _isConnected;
    private bool _isLive;
    private string _resolution = "1280×720";
    private double _fps;
    private int _bitrateKbps;
    private int _rttMs;
    private int _batteryPercent = 100;
    private bool _isFrontCamera;
    private bool _audioEnabled;
    private BitmapSource? _previewFrame;

    public int Slot { get; init; }
    public string VirtualCameraName => $"Gendev Webcam {Slot}";

    public string DeviceName
    {
        get => _deviceName;
        set { _deviceName = value; OnPropertyChanged(); }
    }

    public string Host
    {
        get => _host;
        set { _host = value; OnPropertyChanged(); OnPropertyChanged(nameof(EndpointLabel)); }
    }

    public int TcpPort
    {
        get => _tcpPort;
        set { _tcpPort = value; OnPropertyChanged(); OnPropertyChanged(nameof(EndpointLabel)); }
    }

    public int HttpPort
    {
        get => _httpPort;
        set { _httpPort = value; OnPropertyChanged(); }
    }

    public string EndpointLabel => string.IsNullOrWhiteSpace(Host) ? "Not paired" : $"{Host}:{TcpPort}";

    public string Status
    {
        get => _status;
        set { _status = value; OnPropertyChanged(); }
    }

    public bool IsConnected
    {
        get => _isConnected;
        set { _isConnected = value; OnPropertyChanged(); }
    }

    public bool IsLive
    {
        get => _isLive;
        set { _isLive = value; OnPropertyChanged(); }
    }

    public string Resolution
    {
        get => _resolution;
        set { _resolution = value; OnPropertyChanged(); }
    }

    public double Fps
    {
        get => _fps;
        set { _fps = value; OnPropertyChanged(); OnPropertyChanged(nameof(TelemetrySummary)); }
    }

    public int BitrateKbps
    {
        get => _bitrateKbps;
        set { _bitrateKbps = value; OnPropertyChanged(); OnPropertyChanged(nameof(TelemetrySummary)); }
    }

    public int RttMs
    {
        get => _rttMs;
        set { _rttMs = value; OnPropertyChanged(); OnPropertyChanged(nameof(TelemetrySummary)); }
    }

    public int BatteryPercent
    {
        get => _batteryPercent;
        set { _batteryPercent = value; OnPropertyChanged(); OnPropertyChanged(nameof(TelemetrySummary)); }
    }

    public bool IsFrontCamera
    {
        get => _isFrontCamera;
        set { _isFrontCamera = value; OnPropertyChanged(); }
    }

    public bool AudioEnabled
    {
        get => _audioEnabled;
        set { _audioEnabled = value; OnPropertyChanged(); }
    }

    public BitmapSource? PreviewFrame
    {
        get => _previewFrame;
        set { _previewFrame = value; OnPropertyChanged(); }
    }

    public string TelemetrySummary => IsConnected
        ? $"{Resolution} • {Fps:0.0} FPS • {BitrateKbps} kbps • {RttMs} ms • Bat {BatteryPercent}%"
        : "Waiting for Android phone connection";

    public event PropertyChangedEventHandler? PropertyChanged;

    protected void OnPropertyChanged([CallerMemberName] string? name = null) =>
        PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));
}
