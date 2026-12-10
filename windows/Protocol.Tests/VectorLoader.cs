using System.Text.Json;

namespace PhonePeriph.Protocol.Tests;

internal static class VectorLoader
{
    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
    };

    public static T LoadJson<T>(string fileName)
    {
        string dir = FindVectorsDir();
        string path = Path.Combine(dir, fileName);
        string text = File.ReadAllText(path);
        return JsonSerializer.Deserialize<T>(text, JsonOptions)
            ?? throw new InvalidOperationException($"Failed to deserialize {path}");
    }

    private static string FindVectorsDir()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        while (dir is not null)
        {
            string candidate = Path.Combine(dir.FullName, "protocol-vectors");
            if (Directory.Exists(candidate) && File.Exists(Path.Combine(candidate, "frame_vectors.json")))
            {
                return candidate;
            }
            dir = dir.Parent;
        }
        throw new DirectoryNotFoundException($"Could not locate protocol-vectors from {AppContext.BaseDirectory}");
    }

    public static byte[] HexToBytes(string hex) => Convert.FromHexString(hex);

    public static string ToHex(byte[] bytes) => Convert.ToHexString(bytes).ToLowerInvariant();
}
