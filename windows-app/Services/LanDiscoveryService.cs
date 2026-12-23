using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace GendevWebcam.Windows.Services;

public record DiscoveredPhone(string Name, string Host, int Slot, int TcpPort, int HttpPort);

/// <summary>
/// Fast zero-cloud LAN discovery (iVCam-speed, < 500ms pairing).
/// Broadcasts across ALL active subnet broadcast addresses + 255.255.255.255 every 500ms
/// while waiting for phones, and immediately replies via unicast UDP whenever a phone beacon arrives.
/// </summary>
public sealed class LanDiscoveryService : IDisposable
{
    public const int UdpDiscoveryPort = 47470;
    private readonly CancellationTokenSource _cts = new();
    private UdpClient? _udpClient;
    private Func<int> _activeSlotsProvider = () => 0;

    public event Action<DiscoveredPhone>? PhoneDiscovered;

    public void Start(string pcName, Func<int> activeSlotsProvider, int maxSlots = 8)
    {
        _activeSlotsProvider = activeSlotsProvider;
        try
        {
            _udpClient = new UdpClient();
            _udpClient.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _udpClient.Client.Bind(new IPEndPoint(IPAddress.Any, UdpDiscoveryPort));
            _udpClient.EnableBroadcast = true;

            _ = Task.Run(() => ListenLoopAsync(pcName, maxSlots, _cts.Token));
            _ = Task.Run(() => BeaconLoopAsync(pcName, maxSlots, _cts.Token));
        }
        catch
        {
            // Port may already be in use by another instance
        }
    }

    public void Start(string pcName, int activeSlots, int maxSlots = 8)
        => Start(pcName, () => activeSlots, maxSlots);

    private byte[] BuildPcBeacon(string pcName, int maxSlots)
    {
        var payload = JsonSerializer.Serialize(new
        {
            app = "gendev-webcam",
            role = "pc",
            name = pcName,
            tcpPort = PcTcpServer.ListenPort,
            httpPort = 47472,
            activeSlots = _activeSlotsProvider(),
            maxSlots,
            requiresPassword = false
        });
        return Encoding.UTF8.GetBytes(payload);
    }

    private static List<IPEndPoint> GetBroadcastTargets()
    {
        var targets = new List<IPEndPoint> { new(IPAddress.Broadcast, UdpDiscoveryPort) };
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                    continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork ||
                        IPAddress.IsLoopback(ua.Address) ||
                        ua.IPv4Mask is null)
                        continue;
                    var ipBytes = ua.Address.GetAddressBytes();
                    var maskBytes = ua.IPv4Mask.GetAddressBytes();
                    var bcast = new byte[4];
                    for (int i = 0; i < 4; i++)
                        bcast[i] = (byte)(ipBytes[i] | (~maskBytes[i] & 0xFF));
                    var ep = new IPEndPoint(new IPAddress(bcast), UdpDiscoveryPort);
                    if (!targets.Any(t => t.Address.Equals(ep.Address)))
                        targets.Add(ep);
                }
            }
        }
        catch { }
        return targets;
    }

    private async Task ListenLoopAsync(string pcName, int maxSlots, CancellationToken ct)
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
                    var tcpPort = root.TryGetProperty("tcpPort", out var tp) ? tp.GetInt32() : PcTcpServer.ListenPort;
                    var httpPort = root.TryGetProperty("httpPort", out var hp) ? hp.GetInt32() : 47472;

                    // Reply immediately via unicast so the phone discovers this PC in < 50ms
                    try
                    {
                        var reply = BuildPcBeacon(pcName, maxSlots);
                        await _udpClient.SendAsync(reply, reply.Length,
                            new IPEndPoint(result.RemoteEndPoint.Address, UdpDiscoveryPort));
                    }
                    catch { }

                    PhoneDiscovered?.Invoke(new DiscoveredPhone(name, result.RemoteEndPoint.Address.ToString(), slot, tcpPort, httpPort));
                }
            }
            catch (OperationCanceledException) { break; }
            catch { await Task.Delay(120, ct); }
        }
    }

    private async Task BeaconLoopAsync(string pcName, int maxSlots, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _udpClient is not null)
        {
            try
            {
                var bytes = BuildPcBeacon(pcName, maxSlots);
                foreach (var ep in GetBroadcastTargets())
                {
                    try { await _udpClient.SendAsync(bytes, bytes.Length, ep); } catch { }
                }
            }
            catch { }

            // Fast 500ms beacon while waiting for first phone; relax to 2000ms once connected
            int delayMs = _activeSlotsProvider() == 0 ? 500 : 2000;
            try { await Task.Delay(delayMs, ct); } catch (OperationCanceledException) { break; }
        }
    }

    public void Dispose()
    {
        _cts.Cancel();
        _udpClient?.Dispose();
        _cts.Dispose();
    }
}
