using System.IO.MemoryMappedFiles;

namespace GendevWebcam.Windows.Services;

/// <summary>
/// Shared-memory IPC bridge feeding each smartphone slot (1..8) into its corresponding
/// Windows Media Foundation virtual camera instance (`Gendev Webcam 1` .. `Gendev Webcam 8`).
///
/// Zero-copy ring header layout written to Local\GendevWebcamSlot{slot}:
///   [uint64 sequence] [int64 timestampUs] [uint32 payloadLength] [uint32 flags] [payload...]
/// </summary>
public sealed class VirtualCameraBridge : IDisposable
{
    private const int SharedBufferBytes = 4 * 1024 * 1024; // 4 MB per camera slot
    private readonly Dictionary<int, MemoryMappedFile> _maps = new();
    private readonly Dictionary<int, MemoryMappedViewAccessor> _views = new();
    private readonly Dictionary<int, ulong> _sequences = new();
    private readonly object _gate = new();

    public void PushCodecConfig(int slot, byte[] spsPps) => WriteSlotPacket(slot, spsPps, 0, flags: 0x01);

    public void PushEncodedH264Frame(int slot, byte[] nalPayload, long timestampUs, bool isKeyFrame) =>
        WriteSlotPacket(slot, nalPayload, timestampUs, flags: isKeyFrame ? 0x02u : 0x03u);

    public void PushAudioPcmFrame(int slot, byte[] pcmPayload, long timestampUs) =>
        WriteSlotPacket(slot, pcmPayload, timestampUs, flags: 0x04u);

    private void WriteSlotPacket(int slot, byte[] payload, long timestampUs, uint flags)
    {
        if (payload.Length > SharedBufferBytes - 24) return;
        lock (_gate)
        {
            if (!_views.TryGetValue(slot, out var view))
            {
                var map = MemoryMappedFile.CreateOrOpen($"Local\\GendevWebcamSlot{slot}", SharedBufferBytes);
                view = map.CreateViewAccessor(0, SharedBufferBytes);
                _maps[slot] = map;
                _views[slot] = view;
                _sequences[slot] = 0;
            }

            var seq = _sequences[slot] + 1;
            _sequences[slot] = seq;
            view.Write(8, timestampUs);
            view.Write(16, (uint)payload.Length);
            view.Write(20, flags);
            view.WriteArray(24, payload, 0, payload.Length);
            view.Write(0, seq); // publish sequence last for lock-free reader visibility
        }
    }

    public void Dispose()
    {
        lock (_gate)
        {
            foreach (var v in _views.Values) v.Dispose();
            foreach (var m in _maps.Values) m.Dispose();
            _views.Clear();
            _maps.Clear();
        }
    }
}
