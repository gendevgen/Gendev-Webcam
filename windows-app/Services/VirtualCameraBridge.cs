using System.Diagnostics;
using System.IO;
using System.IO.MemoryMappedFiles;
using Microsoft.Win32;

namespace GendevWebcam.Windows.Services;

/// <summary>
/// Lock-free shared-memory pixel bridge feeding each smartphone slot (1..8) into
/// GendevVirtualCamera.dll (DirectShow source filters: "Gendev Webcam 1" .. "Gendev Webcam 8").
///
/// Header layout (32 bytes, little-endian) matching SharedPixelHeader in GendevVirtualCamera.cpp:
///   [0..7]   uint64 sequence    (incremented AFTER pixel bytes are written)
///   [8..15]  int64  timestampUs
///   [16..19] uint32 width       (<= 1920)
///   [20..23] uint32 height      (<= 1080)
///   [24..27] uint32 stride      (width * 4, top-down BGRA32)
///   [28..31] uint32 active      (1 = live phone frame, 0 = standby card)
/// </summary>
public sealed class VirtualCameraBridge : IDisposable
{
    public const int MaxWidth = 1920;
    public const int MaxHeight = 1080;
    private const int HeaderSize = 32;
    private const int SharedBufferBytes = HeaderSize + (MaxWidth * MaxHeight * 4); // ~8.3 MB per slot
    private const string Slot1Clsid = "{7D4B63A1-9E20-4C8B-B110-474710000001}";

    private readonly Dictionary<int, MemoryMappedFile> _maps = new();
    private readonly Dictionary<int, MemoryMappedViewAccessor> _views = new();
    private readonly Dictionary<int, ulong> _sequences = new();
    private readonly object _gate = new();

    public static string? FindVirtualCameraDll()
    {
        var baseDir = AppContext.BaseDirectory;
        var candidates = new[]
        {
            Path.Combine(baseDir, "virtual-camera", "GendevVirtualCamera64.dll"),
            Path.Combine(baseDir, "virtual-camera", "GendevVirtualCamera.dll"),
            Path.Combine(baseDir, "GendevVirtualCamera64.dll"),
            Path.Combine(baseDir, "GendevVirtualCamera.dll"),
            Path.Combine(baseDir, "virtual-camera", "build64", "Release", "GendevVirtualCamera.dll"),
            Path.Combine(baseDir, "virtual-camera", "build", "Release", "GendevVirtualCamera.dll")
        };
        return candidates.FirstOrDefault(File.Exists);
    }

    public static string? FindVirtualCameraDll32()
    {
        var baseDir = AppContext.BaseDirectory;
        var candidates = new[]
        {
            Path.Combine(baseDir, "virtual-camera", "GendevVirtualCamera32.dll"),
            Path.Combine(baseDir, "GendevVirtualCamera32.dll"),
            Path.Combine(baseDir, "virtual-camera", "build32", "Release", "GendevVirtualCamera.dll")
        };
        return candidates.FirstOrDefault(File.Exists);
    }

    public static string GetLogPath() => Path.Combine(Path.GetTempPath(), "gendev_vcam.log");

    public static bool AreVirtualCamerasRegistered()
    {
        try
        {
            using var key = Registry.ClassesRoot.OpenSubKey($@"CLSID\{Slot1Clsid}\InprocServer32");
            var path = key?.GetValue(null) as string;
            return !string.IsNullOrWhiteSpace(path) && File.Exists(path);
        }
        catch
        {
            return false;
        }
    }

    public static (bool Success, string Message) TryRegisterVirtualCameras()
    {
        var dll64 = FindVirtualCameraDll();
        var dll32 = FindVirtualCameraDll32();
        if (dll64 is null && dll32 is null)
            return (false, "GendevVirtualCamera64.dll not found next to app. Run the official GendevWebcam-Setup installer (.exe).");

        try
        {
            var cmds = new List<string>();
            if (dll64 is not null)
                cmds.Add($"\"%SystemRoot%\\System32\\regsvr32.exe\" /s \"{dll64}\"");
            if (dll32 is not null && Environment.Is64BitOperatingSystem)
                cmds.Add($"\"%SystemRoot%\\SysWOW64\\regsvr32.exe\" /s \"{dll32}\"");

            var psi = new ProcessStartInfo("cmd.exe", $"/c {string.Join(" && ", cmds)}")
            {
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden
            };
            using var proc = Process.Start(psi);
            proc?.WaitForExit(15000);
            var tag = dll32 is not null ? "x64+x86" : "x64";
            return proc?.ExitCode == 0
                ? (true, $"Registered Gendev Webcam 1–4 ({tag})! Restart Zoom/Meet/OBS if open.")
                : (false, $"Registration exited with code {proc?.ExitCode ?? -1}.");
        }
        catch (Exception ex)
        {
            return (false, $"Registration cancelled or failed: {ex.Message}");
        }
    }

    public void PushBgra32Frame(int slot, byte[] bgraPixels, int width, int height, int stride, long timestampUs)
    {
        if (slot < 1 || slot > 8 || width <= 0 || height <= 0) return;
        if (width > MaxWidth || height > MaxHeight) return;
        int byteCount = stride * height;
        if (byteCount <= 0 || byteCount > bgraPixels.Length || byteCount > SharedBufferBytes - HeaderSize) return;

        lock (_gate)
        {
            var view = EnsureView(slot);
            var seq = _sequences[slot] + 1;
            _sequences[slot] = seq;

            // Write metadata and pixels first, publish sequence last
            view.Write(8, timestampUs);
            view.Write(16, (uint)width);
            view.Write(20, (uint)height);
            view.Write(24, (uint)stride);
            view.Write(28, 1u); // active = 1
            view.WriteArray(HeaderSize, bgraPixels, 0, byteCount);
            view.Write(0, seq);
        }
    }

    public void MarkSlotStandby(int slot)
    {
        lock (_gate)
        {
            if (!_views.TryGetValue(slot, out var view)) return;
            var seq = _sequences[slot] + 1;
            _sequences[slot] = seq;
            view.Write(28, 0u); // active = 0
            view.Write(0, seq);
        }
    }

    private MemoryMappedViewAccessor EnsureView(int slot)
    {
        if (_views.TryGetValue(slot, out var existing)) return existing;

        MemoryMappedFile map;
        try
        {
            map = MemoryMappedFile.CreateOrOpen($@"Global\GendevWebcamFrame_{slot}", SharedBufferBytes);
        }
        catch
        {
            // Non-admin interactive sessions share Local\ seamlessly with Zoom, Meet, Discord, and OBS
            map = MemoryMappedFile.CreateOrOpen($@"Local\GendevWebcamFrame_{slot}", SharedBufferBytes);
        }
        var view = map.CreateViewAccessor(0, SharedBufferBytes);
        _maps[slot] = map;
        _views[slot] = view;
        _sequences[slot] = 0;
        return view;
    }

    public void Dispose()
    {
        lock (_gate)
        {
            foreach (var slot in _views.Keys.ToList())
            {
                try { _views[slot].Write(28, 0u); } catch { }
            }
            foreach (var v in _views.Values) v.Dispose();
            foreach (var m in _maps.Values) m.Dispose();
            _views.Clear();
            _maps.Clear();
        }
    }
}
