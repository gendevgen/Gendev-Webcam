using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace GendevWebcam.Windows.Services;

public record DiscoveredPhone(string Name, string Host, int Slot, int TcpPort, int HttpPort);

/// <summary>
/// Zero-cloud LAN discovery matching the Android app's UDP 47470 broadcast beacon.
/// Broadcasts PC presence every 3 seconds and listens for Android smartphone beacons.
/// </summary>
public sealed class LanDiscoveryService : IDisposable
{
    public const int UdpDiscoveryPort = 47470;
    private readonly CancellationTokenSource _cts = new();
    private UdpClient? _udpClient;
    private Task? _listenTask;
    private Task? _beaconTask;

    public event Action<DiscoveredPhone>? PhoneDiscovered;

    public void Start(string pcName, int activeSlots, int maxSlots = 8)
    {
        try
        {
            _udpClient = new UdpClient(new IPEndPoint(IPAddress.Any, UdpDiscoveryPort))
            {
                EnableBroadcast = true
            };
            _listenTask = Task.Run(() => ListenLoopAsync(_cts.Token));
            _beaconTask = Task.Run(() => BeaconLoopAsync(pcName, () => activeSlots, maxSlots, _cts.Token));
        }
        catch
        {
            // Port may already be in use by another instance
        }
    }

    private async Task ListenLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _udpClient is not null)
        {
            try
            {
                var result = await _udpClient.ReceiveAsync(ct);
                var jsonText = Encoding.UTF8.GetString(result.Buffer);
                using var doc = JsonDocument.Parse(jsonText);
                var root = doc.RootElement;
                if (root.TryGetProperty("app", out var app) && app.GetString() == "gendev-webcam" &&
                    root.TryGetProperty("role", out var role) && role.GetString() == "phone")
                {
                    var name = root.TryGetProperty("name", out var n) ? n.GetString() ?? "Android Phone" : "Android Phone";
                    var slot = root.TryGetProperty("slot", out var s) ? Math.Clamp(s.GetInt32(), 1, 8) : 1;
                    var tcpPort = root.TryGetProperty("tcpPort", out var tp) ? tp.GetInt32() : 47471;
                    var httpPort = root.TryGetProperty("httpPort", out var hp) ? hp.GetInt32() : 47472;
                    PhoneDiscovered?.Invoke(new DiscoveredPhone(name, result.RemoteEndPoint.Address.ToString(), slot, tcpPort, httpPort));
                }
            }
            catch (OperationCanceledException) { break; }
            catch { await Task.Delay(250, ct); }
        }
    }

    private async Task BeaconLoopAsync(string pcName, Func<int> activeSlots, int maxSlots, CancellationToken ct)
    {
        var broadcastEp = new IPEndPoint(IPAddress.Broadcast, UdpDiscoveryPort);
        while (!ct.IsCancellationRequested && _udpClient is not null)
        {
            try
            {
                var payload = JsonSerializer.Serialize(new
                {
                    app = "gendev-webcam",
                    role = "pc",
                    name = pcName,
                    tcpPort = 47471,
                    httpPort = 47472,
                    activeSlots = activeSlots(),
                    maxSlots,
                    requiresPassword = false
                });
                var bytes = Encoding.UTF8.GetBytes(payload);
                await _udpClient.SendAsync(bytes, bytes.Length, broadcastEp);
            }
            catch { }
            try { await Task.Delay(3000, ct); } catch (OperationCanceledException) { break; }
        }
    }

    public void Dispose()
    {
        _cts.Cancel();
        _udpClient?.Dispose();
        _cts.Dispose();
    }
}
