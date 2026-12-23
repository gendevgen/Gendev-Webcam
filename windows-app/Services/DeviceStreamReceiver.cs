using System.Buffers.Binary;
using System.IO;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using GendevWebcam.Windows.Models;

namespace GendevWebcam.Windows.Services;

/// <summary>
/// Independent per-smartphone stream receiver:
///  - TCP port 47471: Low-latency H.264/Audio/Telemetry/Remote-Control channel.
///  - HTTP port 47472/video: Real-time MJPEG frame stream decoded directly into BGRA32 pixels
///    for BOTH the WPF dashboard preview AND the DirectShow Virtual Camera shared memory ring
///    ("Gendev Webcam 1" .. "Gendev Webcam 4" in Zoom, Meet, Discord, and OBS).
/// </summary>
public sealed class DeviceStreamReceiver : IDisposable
{
    private readonly DeviceSession _session;
    private readonly VirtualCameraBridge _vcam;
    private readonly Action<Action> _uiDispatch;
    private CancellationTokenSource? _cts;
    private TcpClient? _controlClient;
    private NetworkStream? _controlStream;
    private byte[] _pixelBuffer = Array.Empty<byte>();
    private static readonly HttpClient SharedHttp = new() { Timeout = Timeout.InfiniteTimeSpan };
    private long _lastFrameTicks;
    private long _liveFramesWindow;
    private long _liveBytesWindow;

    public DeviceStreamReceiver(DeviceSession session, VirtualCameraBridge vcam, Action<Action> uiDispatch)
    {
        _session = session;
        _vcam = vcam;
        _uiDispatch = uiDispatch;
    }

    public void Start()
    {
        Stop();
        if (string.IsNullOrWhiteSpace(_session.Host)) return;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        _ = Task.Run(() => RunH264ControlLoopAsync(token), token);
        _ = Task.Run(() => RunMjpegPixelLoopAsync(token), token);
        _ = Task.Run(() => RunMetricsLoopAsync(token), token);
    }

    public void Stop()
    {
        _cts?.Cancel();
        _controlStream?.Dispose();
        _controlClient?.Dispose();
        _controlStream = null;
        _controlClient = null;
        _cts?.Dispose();
        _cts = null;
        _vcam.MarkSlotStandby(_session.Slot);
        _uiDispatch(() =>
        {
            _session.IsConnected = false;
            _session.IsLive = false;
            _session.Status = "Disconnected";
        });
    }

    public async Task SendCommandAsync(object commandObj)
    {
        if (_controlStream is null) return;
        try
        {
            var line = JsonSerializer.Serialize(commandObj) + "\n";
            var bytes = Encoding.UTF8.GetBytes(line);
            await _controlStream.WriteAsync(bytes);
            await _controlStream.FlushAsync();
        }
        catch { }
    }

    private bool HasRecentVideoFrame()
    {
        var last = Interlocked.Read(ref _lastFrameTicks);
        return last > 0 && (DateTime.UtcNow.Ticks - last) < TimeSpan.FromSeconds(2).Ticks;
    }

    private async Task RunMetricsLoopAsync(CancellationToken ct)
    {
        var clock = System.Diagnostics.Stopwatch.StartNew();
        while (!ct.IsCancellationRequested)
        {
            try { await Task.Delay(1000, ct); } catch (OperationCanceledException) { break; }
            long frames = Interlocked.Exchange(ref _liveFramesWindow, 0);
            long bytes = Interlocked.Exchange(ref _liveBytesWindow, 0);
            double elapsedMs = Math.Max(1.0, clock.Elapsed.TotalMilliseconds);
            clock.Restart();

            double fps = frames * 1000.0 / elapsedMs;
            int kbps = (int)((bytes * 8.0) / elapsedMs);
            if (frames > 0 || HasRecentVideoFrame())
            {
                _uiDispatch(() =>
                {
                    _session.Fps = fps;
                    _session.BitrateKbps = kbps;
                    _session.IsLive = true;
                    _session.IsConnected = true;
                    _session.Status = $"Live → {_session.VirtualCameraName}";
                });
            }
        }
    }

    private async Task RunH264ControlLoopAsync(CancellationToken ct)
    {
        var header = new byte[13];
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var sw = System.Diagnostics.Stopwatch.StartNew();
                using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                connectCts.CancelAfter(1200);
                _controlClient = new TcpClient { NoDelay = true, ReceiveBufferSize = 256 * 1024 };
                await _controlClient.ConnectAsync(_session.Host, _session.TcpPort, connectCts.Token);
                _controlStream = _controlClient.GetStream();
                sw.Stop();

                _uiDispatch(() =>
                {
                    _session.IsConnected = true;
                    _session.IsLive = true;
                    _session.RttMs = (int)Math.Max(1, sw.ElapsedMilliseconds);
                    _session.Status = "Live → " + _session.VirtualCameraName;
                });

                while (!ct.IsCancellationRequested && _controlClient.Connected)
                {
                    await ReadExactAsync(_controlStream, header, ct);
                    byte pktType = header[0];
                    int payloadLen = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(9, 4));
                    if (payloadLen <= 0 || payloadLen > 8 * 1024 * 1024) continue;

                    var payload = new byte[payloadLen];
                    await ReadExactAsync(_controlStream, payload, ct);

                    if (pktType == 0x02 || pktType == 0x03)
                    {
                        Interlocked.Add(ref _liveBytesWindow, 13 + payloadLen);
                    }
                    else if (pktType == 0x06) // Single-port JPEG frame over TCP 47471
                    {
                        DecodeAndPublishFrame(payload);
                    }
                    else if (pktType == 0x05)
                    {
                        HandleJsonPacket(payload);
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested) { break; }
            catch
            {
                if (!HasRecentVideoFrame())
                {
                    _uiDispatch(() =>
                    {
                        _session.IsConnected = false;
                        _session.IsLive = false;
                        _session.Status = "Connecting (TCP 47471)…";
                    });
                }
                try { await Task.Delay(600, ct); } catch (OperationCanceledException) { break; }
            }
        }
    }

    private async Task RunMjpegPixelLoopAsync(CancellationToken ct)
    {
        var url = $"http://{_session.Host}:{_session.HttpPort}/video";
        var buffer = new List<byte>(128 * 1024);
        var chunk = new byte[32 * 1024];

        while (!ct.IsCancellationRequested)
        {
            try
            {
                using var reqCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                reqCts.CancelAfter(2500);
                using var resp = await SharedHttp.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, reqCts.Token);
                resp.EnsureSuccessStatusCode();
                using var stream = await resp.Content.ReadAsStreamAsync(ct);

                while (!ct.IsCancellationRequested)
                {
                    int read = await stream.ReadAsync(chunk, ct);
                    if (read <= 0) break;
                    for (int i = 0; i < read; i++) buffer.Add(chunk[i]);

                    while (true)
                    {
                        int soi = FindMarker(buffer, 0xFF, 0xD8, 0);
                        if (soi < 0)
                        {
                            if (buffer.Count > 2) buffer.RemoveRange(0, buffer.Count - 2);
                            break;
                        }
                        int eoi = FindMarker(buffer, 0xFF, 0xD9, soi + 2);
                        if (eoi < 0) break;

                        int len = (eoi + 2) - soi;
                        var jpeg = buffer.GetRange(soi, len).ToArray();
                        buffer.RemoveRange(0, eoi + 2);
                        DecodeAndPublishFrame(jpeg);
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested) { break; }
            catch
            {
                if (!HasRecentVideoFrame()) _vcam.MarkSlotStandby(_session.Slot);
                try { await Task.Delay(600, ct); } catch (OperationCanceledException) { break; }
            }
        }
    }

    private void DecodeAndPublishFrame(byte[] jpegBytes)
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

            // Convert to BGRA32 and push immediately into the DirectShow virtual camera shared memory
            BitmapSource source = bmp;
            if (source.Format != PixelFormats.Bgr32 && source.Format != PixelFormats.Bgra32)
            {
                var conv = new FormatConvertedBitmap(source, PixelFormats.Bgr32, null, 0);
                conv.Freeze();
                source = conv;
            }

            int width = Math.Min(source.PixelWidth, VirtualCameraBridge.MaxWidth);
            int height = Math.Min(source.PixelHeight, VirtualCameraBridge.MaxHeight);
            int stride = source.PixelWidth * 4;
            int needed = stride * source.PixelHeight;
            if (_pixelBuffer.Length < needed) _pixelBuffer = new byte[needed];
            source.CopyPixels(_pixelBuffer, stride, 0);

            long tsUs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L;
            _vcam.PushBgra32Frame(_session.Slot, _pixelBuffer, width, height, stride, tsUs);

            Interlocked.Exchange(ref _lastFrameTicks, DateTime.UtcNow.Ticks);
            Interlocked.Increment(ref _liveFramesWindow);
            Interlocked.Add(ref _liveBytesWindow, jpegBytes.Length);

            // Also update the WPF dashboard preview
            _uiDispatch(() =>
            {
                _session.PreviewFrame = bmp;
                _session.IsLive = true;
            });
        }
        catch { }
    }

    private void HandleJsonPacket(byte[] payload)
    {
        try
        {
            using var doc = JsonDocument.Parse(payload);
            var root = doc.RootElement;
            _uiDispatch(() =>
            {
                if (root.TryGetProperty("deviceName", out var dn)) _session.DeviceName = dn.GetString() ?? _session.DeviceName;
                if (root.TryGetProperty("width", out var w) && root.TryGetProperty("height", out var h))
                    _session.Resolution = $"{w.GetInt32()}×{h.GetInt32()}";
                if (root.TryGetProperty("batteryPercent", out var bat)) _session.BatteryPercent = bat.GetInt32();
                if (root.TryGetProperty("isFrontCamera", out var fc)) _session.IsFrontCamera = fc.GetBoolean();
                if (root.TryGetProperty("audioEnabled", out var ae)) _session.AudioEnabled = ae.GetBoolean();
            });
        }
        catch { }
    }

    private static int FindMarker(List<byte> buf, byte b0, byte b1, int start)
    {
        for (int i = start; i < buf.Count - 1; i++)
            if (buf[i] == b0 && buf[i + 1] == b1) return i;
        return -1;
    }

    private static async Task ReadExactAsync(NetworkStream stream, byte[] dst, CancellationToken ct)
    {
        int offset = 0;
        while (offset < dst.Length)
        {
            int n = await stream.ReadAsync(dst.AsMemory(offset, dst.Length - offset), ct);
            if (n <= 0) throw new EndOfStreamException("Stream closed");
            offset += n;
        }
    }

    public void Dispose() => Stop();
}
