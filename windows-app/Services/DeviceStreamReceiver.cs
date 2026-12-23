using System.Buffers.Binary;
using System.IO;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Windows.Media.Imaging;
using GendevWebcam.Windows.Models;

namespace GendevWebcam.Windows.Services;

/// <summary>
/// Dual-path independent receiver per Android smartphone:
///  1. Framed TCP H.264/Audio/Control client (port 47471) for ultra-low-latency streaming & remote commands.
///  2. MJPEG preview stream decoder (port 47472/video) for zero-dependency live dashboard previews.
/// </summary>
public sealed class DeviceStreamReceiver : IDisposable
{
    private readonly DeviceSession _session;
    private readonly VirtualCameraBridge _vcam;
    private readonly Action<Action> _uiDispatch;
    private CancellationTokenSource? _cts;
    private TcpClient? _controlClient;
    private NetworkStream? _controlStream;
    private static readonly HttpClient SharedHttp = new() { Timeout = Timeout.InfiniteTimeSpan };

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
        _ = Task.Run(() => RunMjpegPreviewLoopAsync(token), token);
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

    private async Task RunH264ControlLoopAsync(CancellationToken ct)
    {
        var header = new byte[13];
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var sw = System.Diagnostics.Stopwatch.StartNew();
                _controlClient = new TcpClient { NoDelay = true, ReceiveBufferSize = 256 * 1024 };
                await _controlClient.ConnectAsync(_session.Host, _session.TcpPort, ct);
                _controlStream = _controlClient.GetStream();
                sw.Stop();

                _uiDispatch(() =>
                {
                    _session.IsConnected = true;
                    _session.IsLive = true;
                    _session.RttMs = (int)Math.Max(1, sw.ElapsedMilliseconds);
                    _session.Status = "Connected (H.264 TCP)";
                });

                long bytesWindow = 0;
                long framesWindow = 0;
                var metricClock = System.Diagnostics.Stopwatch.StartNew();

                while (!ct.IsCancellationRequested && _controlClient.Connected)
                {
                    await ReadExactAsync(_controlStream, header, ct);
                    byte pktType = header[0];
                    long timestampUs = BinaryPrimitives.ReadInt64BigEndian(header.AsSpan(1, 8));
                    int payloadLen = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(9, 4));
                    if (payloadLen <= 0 || payloadLen > 8 * 1024 * 1024) continue;

                    var payload = new byte[payloadLen];
                    await ReadExactAsync(_controlStream, payload, ct);
                    bytesWindow += 13 + payloadLen;

                    switch (pktType)
                    {
                        case 0x01: // H.264 SPS/PPS
                            _vcam.PushCodecConfig(_session.Slot, payload);
                            break;
                        case 0x02: // H.264 IDR Keyframe
                        case 0x03: // H.264 P/B frame
                            framesWindow++;
                            _vcam.PushEncodedH264Frame(_session.Slot, payload, timestampUs, pktType == 0x02);
                            break;
                        case 0x04: // PCM16 mono 48kHz audio
                            _vcam.PushAudioPcmFrame(_session.Slot, payload, timestampUs);
                            break;
                        case 0x05: // JSON status / pong
                            HandleJsonPacket(payload);
                            break;
                    }

                    if (metricClock.ElapsedMilliseconds >= 1000)
                    {
                        double fps = framesWindow * 1000.0 / metricClock.ElapsedMilliseconds;
                        int kbps = (int)((bytesWindow * 8L) / metricClock.ElapsedMilliseconds);
                        bytesWindow = 0;
                        framesWindow = 0;
                        metricClock.Restart();
                        _uiDispatch(() =>
                        {
                            _session.Fps = fps;
                            _session.BitrateKbps = kbps;
                        });
                    }
                }
            }
            catch (OperationCanceledException) { break; }
            catch (Exception ex)
            {
                _uiDispatch(() =>
                {
                    _session.IsConnected = false;
                    _session.IsLive = false;
                    _session.Status = $"Reconnecting ({ex.Message})";
                });
                try { await Task.Delay(2000, ct); } catch (OperationCanceledException) { break; }
            }
        }
    }

    private async Task RunMjpegPreviewLoopAsync(CancellationToken ct)
    {
        var url = $"http://{_session.Host}:{_session.HttpPort}/video";
        var buffer = new List<byte>(128 * 1024);
        var chunk = new byte[16 * 1024];

        while (!ct.IsCancellationRequested)
        {
            try
            {
                using var resp = await SharedHttp.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct);
                resp.EnsureSuccessStatusCode();
                using var stream = await resp.Content.ReadAsStreamAsync(ct);

                while (!ct.IsCancellationRequested)
                {
                    int read = await stream.ReadAsync(chunk, ct);
                    if (read <= 0) break;
                    for (int i = 0; i < read; i++) buffer.Add(chunk[i]);

                    // Extract JPEG SOI (FF D8) .. EOI (FF D9)
                    while (true)
                    {
                        int soi = FindMarker(buffer, 0xFF, 0xD8, 0);
                        if (soi < 0) { if (buffer.Count > 2) buffer.RemoveRange(0, buffer.Count - 2); break; }
                        int eoi = FindMarker(buffer, 0xFF, 0xD9, soi + 2);
                        if (eoi < 0) break;

                        int len = (eoi + 2) - soi;
                        var jpeg = buffer.GetRange(soi, len).ToArray();
                        buffer.RemoveRange(0, eoi + 2);
                        DecodePreviewFrame(jpeg);
                    }
                }
            }
            catch (OperationCanceledException) { break; }
            catch { try { await Task.Delay(2000, ct); } catch (OperationCanceledException) { break; } }
        }
    }

    private void DecodePreviewFrame(byte[] jpegBytes)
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
            _uiDispatch(() => _session.PreviewFrame = bmp);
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
