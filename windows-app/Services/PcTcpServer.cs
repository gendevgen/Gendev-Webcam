using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using GendevWebcam.Windows.Models;

namespace GendevWebcam.Windows.Services;

/// <summary>
/// Inbound TCP server listening on 0.0.0.0:47471 (iVCam-style architecture).
/// Eliminates "failed to connect after 3500ms" when an Android phone connects directly
/// to this PC's IP address or discovers this PC via UDP 47470.
///
/// Accepts single-port framed binary packets:
///   0x01 = H.264 SPS/PPS
///   0x02 = H.264 IDR
///   0x03 = H.264 P-frame
///   0x04 = PCM16 audio
///   0x05 = JSON hello / telemetry / ping
///   0x06 = JPEG video frame (decoded immediately to BGRA32 -> DirectShow Virtual Camera + WPF preview)
/// </summary>
public sealed class PcTcpServer : IDisposable
{
    public const int ListenPort = 47471;
    private readonly IReadOnlyList<DeviceSession> _sessions;
    private readonly VirtualCameraBridge _vcam;
    private readonly Action<Action> _uiDispatch;
    private readonly Action<string> _onStatus;
    private readonly CancellationTokenSource _cts = new();
    private TcpListener? _listener;
    private readonly Dictionary<int, ClientHandle> _activeBySlot = new();
    private readonly object _gate = new();

    public event Action<int>? SlotConnected;

    public bool HasActiveSlot(int slot)
    {
        lock (_gate) return _activeBySlot.ContainsKey(slot);
    }

    public int ActiveSlotCount
    {
        get { lock (_gate) return _activeBySlot.Count; }
    }

    public PcTcpServer(
        IReadOnlyList<DeviceSession> sessions,
        VirtualCameraBridge vcam,
        Action<Action> uiDispatch,
        Action<string> onStatus)
    {
        _sessions = sessions;
        _vcam = vcam;
        _uiDispatch = uiDispatch;
        _onStatus = onStatus;
    }

    public static List<string> GetLocalIpv4Addresses()
    {
        var result = new List<string>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                    continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily == AddressFamily.InterNetwork &&
                        !IPAddress.IsLoopback(ua.Address))
                    {
                        var ip = ua.Address.ToString();
                        if (!ip.StartsWith("169.254.")) result.Add(ip);
                    }
                }
            }
        }
        catch { }
        return result.Count > 0 ? result : new List<string> { "127.0.0.1" };
    }

    public void Start()
    {
        try
        {
            _listener = new TcpListener(IPAddress.Any, ListenPort);
            _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _listener.Start(16);
            _ = Task.Run(() => AcceptLoopAsync(_cts.Token));
        }
        catch (Exception ex)
        {
            _onStatus($"TCP server port {ListenPort} busy: {ex.Message}");
        }
    }

    public async Task SendCommandToSlotAsync(int slot, object commandObj)
    {
        ClientHandle? handle;
        lock (_gate) _activeBySlot.TryGetValue(slot, out handle);
        if (handle is null) return;
        try
        {
            var bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(commandObj) + "\n");
            await handle.Stream.WriteAsync(bytes);
            await handle.Stream.FlushAsync();
        }
        catch { }
    }

    public void DisconnectSlot(int slot)
    {
        ClientHandle? handle;
        lock (_gate)
        {
            if (_activeBySlot.Remove(slot, out handle))
            {
                try { handle.Client.Close(); } catch { }
            }
        }
        _vcam.MarkSlotStandby(slot);
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _listener is not null)
        {
            try
            {
                var client = await _listener.AcceptTcpClientAsync(ct);
                client.NoDelay = true;
                client.ReceiveBufferSize = 512 * 1024;
                _ = Task.Run(() => HandleClientAsync(client, ct), ct);
            }
            catch (OperationCanceledException) { break; }
            catch { await Task.Delay(200, ct); }
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken ct)
    {
        var remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address.ToString() ?? "Phone";
        int assignedSlot = 0;
        byte[] pixelBuffer = Array.Empty<byte>();
        var header = new byte[13];

        try
        {
            using var stream = client.GetStream();
            long framesWindow = 0;
            long bytesWindow = 0;
            var clock = System.Diagnostics.Stopwatch.StartNew();

            while (!ct.IsCancellationRequested && client.Connected)
            {
                await ReadExactAsync(stream, header, ct);
                byte pktType = header[0];
                int len = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(9, 4));
                if (len <= 0 || len > 8 * 1024 * 1024) continue;

                var payload = new byte[len];
                await ReadExactAsync(stream, payload, ct);
                bytesWindow += 13 + len;

                if (pktType == 0x05) // JSON hello / status / pong
                {
                    using var doc = JsonDocument.Parse(payload);
                    var root = doc.RootElement;
                    if (assignedSlot == 0)
                    {
                        int requestedSlot = root.TryGetProperty("slot", out var sl) ? Math.Clamp(sl.GetInt32(), 1, _sessions.Count) : 1;
                        assignedSlot = requestedSlot;
                        lock (_gate)
                        {
                            if (_activeBySlot.TryGetValue(assignedSlot, out var prev))
                            {
                                try { prev.Client.Close(); } catch { }
                            }
                            _activeBySlot[assignedSlot] = new ClientHandle(client, stream);
                        }
                        SlotConnected?.Invoke(assignedSlot);
                        var s = _sessions[assignedSlot - 1];
                        _uiDispatch(() =>
                        {
                            s.Host = remoteIp;
                            s.TcpPort = ListenPort;
                            s.IsConnected = true;
                            s.IsLive = true;
                            s.Status = $"Connected (Live → {s.VirtualCameraName})";
                        });
                        _onStatus($"Phone connected from {remoteIp} → Gendev Webcam {assignedSlot}");
                    }

                    var session = _sessions[assignedSlot - 1];
                    _uiDispatch(() =>
                    {
                        if (root.TryGetProperty("deviceName", out var dn)) session.DeviceName = dn.GetString() ?? session.DeviceName;
                        if (root.TryGetProperty("width", out var w) && root.TryGetProperty("height", out var h))
                            session.Resolution = $"{w.GetInt32()}×{h.GetInt32()}";
                        if (root.TryGetProperty("batteryPercent", out var bat)) session.BatteryPercent = bat.GetInt32();
                        if (root.TryGetProperty("isFrontCamera", out var fc)) session.IsFrontCamera = fc.GetBoolean();
                        if (root.TryGetProperty("audioEnabled", out var ae)) session.AudioEnabled = ae.GetBoolean();
                    });
                }
                else if (pktType == 0x06) // JPEG frame directly inside TCP 47471
                {
                    if (assignedSlot == 0) assignedSlot = AssignFallbackSlot(client, stream, remoteIp);
                    framesWindow++;
                    DecodeAndPublishJpeg(assignedSlot, payload, ref pixelBuffer);
                }

                if (assignedSlot > 0 && clock.ElapsedMilliseconds >= 1000)
                {
                    double fps = framesWindow * 1000.0 / clock.ElapsedMilliseconds;
                    int kbps = (int)((bytesWindow * 8L) / clock.ElapsedMilliseconds);
                    framesWindow = 0;
                    bytesWindow = 0;
                    clock.Restart();
                    var s = _sessions[assignedSlot - 1];
                    _uiDispatch(() =>
                    {
                        s.Fps = fps;
                        s.BitrateKbps = kbps;
                    });
                }
            }
        }
        catch { }
        finally
        {
            if (assignedSlot > 0)
            {
                lock (_gate)
                {
                    if (_activeBySlot.TryGetValue(assignedSlot, out var cur) && cur.Client == client)
                        _activeBySlot.Remove(assignedSlot);
                }
                _vcam.MarkSlotStandby(assignedSlot);
                var s = _sessions[assignedSlot - 1];
                _uiDispatch(() =>
                {
                    s.IsConnected = false;
                    s.IsLive = false;
                    s.Status = "Disconnected";
                });
            }
            try { client.Close(); } catch { }
        }
    }

    private int AssignFallbackSlot(TcpClient client, NetworkStream stream, string remoteIp)
    {
        int slot = 1;
        lock (_gate)
        {
            for (int i = 1; i <= _sessions.Count; i++)
            {
                if (!_activeBySlot.ContainsKey(i)) { slot = i; break; }
            }
            _activeBySlot[slot] = new ClientHandle(client, stream);
        }
        SlotConnected?.Invoke(slot);
        var s = _sessions[slot - 1];
        _uiDispatch(() =>
        {
            s.Host = remoteIp;
            s.IsConnected = true;
            s.IsLive = true;
            s.Status = $"Connected (Live → {s.VirtualCameraName})";
        });
        return slot;
    }

    private void DecodeAndPublishJpeg(int slot, byte[] jpegBytes, ref byte[] pixelBuffer)
    {
        try
        {
            using var ms = new MemoryStream(jpegBytes);
            var bmp = new BitmapImage();
            bmp.BeginInit();
            bmp.CacheOption = BitmapCacheOption.OnLoad;
            bmp.StreamSource = ms;
            bmp.EndInit();
            bmp.Freeze();

            BitmapSource src = bmp;
            if (src.Format != PixelFormats.Bgr32 && src.Format != PixelFormats.Bgra32)
            {
                var conv = new FormatConvertedBitmap(src, PixelFormats.Bgr32, null, 0);
                conv.Freeze();
                src = conv;
            }

            int width = Math.Min(src.PixelWidth, VirtualCameraBridge.MaxWidth);
            int height = Math.Min(src.PixelHeight, VirtualCameraBridge.MaxHeight);
            int stride = src.PixelWidth * 4;
            int needed = stride * src.PixelHeight;
            if (pixelBuffer.Length < needed) pixelBuffer = new byte[needed];
            src.CopyPixels(pixelBuffer, stride, 0);

            long tsUs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L;
            _vcam.PushBgra32Frame(slot, pixelBuffer, width, height, stride, tsUs);

            var session = _sessions[slot - 1];
            _uiDispatch(() =>
            {
                session.PreviewFrame = bmp;
                session.IsLive = true;
            });
        }
        catch { }
    }

    private static async Task ReadExactAsync(NetworkStream stream, byte[] dst, CancellationToken ct)
    {
        int offset = 0;
        while (offset < dst.Length)
        {
            int n = await stream.ReadAsync(dst.AsMemory(offset, dst.Length - offset), ct);
            if (n <= 0) throw new EndOfStreamException("Client closed");
            offset += n;
        }
    }

    public void Dispose()
    {
        _cts.Cancel();
        try { _listener?.Stop(); } catch { }
        lock (_gate)
        {
            foreach (var h in _activeBySlot.Values)
            {
                try { h.Client.Close(); } catch { }
            }
            _activeBySlot.Clear();
        }
        _cts.Dispose();
    }

    private sealed record ClientHandle(TcpClient Client, NetworkStream Stream);
}
