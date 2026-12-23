using System.Diagnostics;
using System.IO;
using System.IO.MemoryMappedFiles;

namespace GendevWebcam.Windows.Services;

/// <summary>
/// Shared-memory IPC bridge feeding each smartphone slot (1..8) into its corresponding
/// Windows Media Foundation virtual camera instance (`Gendev Webcam 1` .. `Gendev Webcam 8`).
/// Includes 1-click automatic registration helper (self-elevating UAC when needed).
/// </summary>
public sealed class VirtualCameraBridge : IDisposable
{
    private const int SharedBufferBytes = 4 * 1024 * 1024; // 4 MB per camera slot
    private readonly Dictionary<int, MemoryMappedFile> _maps = new();
    private readonly Dictionary<int, MemoryMappedViewAccessor> _views = new();
    private readonly Dictionary<int, ulong> _sequences = new();
    private readonly object _gate = new();

    public static string? FindVirtualCameraDll()
    {
        var baseDir = AppContext.BaseDirectory;
        var candidates = new[]
        {
            Path.Combine(baseDir, "virtual-camera", "GendevVirtualCamera.dll"),
            Path.Combine(baseDir, "GendevVirtualCamera.dll"),
            Path.Combine(baseDir, "virtual-camera", "build", "Release", "GendevVirtualCamera.dll")
        };
        return candidates.FirstOrDefault(File.Exists);
    }

    public static (bool Success, string Message) TryRegisterVirtualCameras()
    {
        var dll = FindVirtualCameraDll();
        if (dll is null)
            return (false, "GendevVirtualCamera.dll not found next to app. Use the GitHub Release zip.");

        try
        {
            var psi = new ProcessStartInfo("regsvr32.exe", $"/s \"{dll}\"")
            {
                UseShellExecute = true,
                Verb = "runas" // Triggers standard Windows UAC prompt automatically
            };
            using var proc = Process.Start(psi);
            proc?.WaitForExit(15000);
            return proc?.ExitCode == 0
                ? (true, "Registered Gendev Webcam 1–4. Restart Zoom/Meet/OBS if open.")
                : (false, $"Registration exited with code {proc?.ExitCode ?? -1}.");
        }
        catch (Exception ex)
        {
            return (false, $"Registration cancelled or failed: {ex.Message}");
        }
    }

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
