using Xunit;

namespace PhonePeriph.Protocol.Tests;

public sealed class HidPayloadsTests
{
    private sealed record MouseVector(
        string Name,
        short Dx,
        short Dy,
        short Wheel,
        byte ButtonsMask,
        string PayloadHex);

    private sealed record KeyboardVector(
        string Name,
        byte Op,
        string? Text,
        ushort? VirtualKeyCode,
        string? RawDataHex,
        string PayloadHex);

    private sealed record HidVectorsFile(
        List<MouseVector> Mouse,
        List<KeyboardVector> Keyboard);

    private readonly HidVectorsFile _vectors = VectorLoader.LoadJson<HidVectorsFile>("hid_vectors.json");

    [Fact]
    public void GoldenMouseVectors()
    {
        foreach (var v in _vectors.Mouse)
        {
            var ev = new MouseEvent(v.Dx, v.Dy, v.Wheel, v.ButtonsMask);
            Assert.Equal(v.PayloadHex, VectorLoader.ToHex(ev.Encode()));
            Assert.Equal(ev, MouseEvent.Decode(VectorLoader.HexToBytes(v.PayloadHex)));
        }

        Assert.Throws<ProtocolException>(() => MouseEvent.Decode(new byte[6]));
    }

    [Fact]
    public void GoldenKeyboardVectors()
    {
        foreach (var v in _vectors.Keyboard)
        {
            byte[] expectedBytes = VectorLoader.HexToBytes(v.PayloadHex);
            var decoded = KeyboardEvent.Decode(expectedBytes);
            switch (v.Op)
            {
                case KeyboardEvent.OpText:
                    Assert.Equal(new KeyboardEvent.Text(v.Text!), decoded);
                    break;
                case KeyboardEvent.OpKeyDown:
                    Assert.Equal(new KeyboardEvent.KeyDown(v.VirtualKeyCode!.Value), decoded);
                    break;
                case KeyboardEvent.OpKeyUp:
                    Assert.Equal(new KeyboardEvent.KeyUp(v.VirtualKeyCode!.Value), decoded);
                    break;
                default:
                    Assert.Equal(new KeyboardEvent.Unknown(v.Op, VectorLoader.HexToBytes(v.RawDataHex!)), decoded);
                    break;
            }
            Assert.Equal(v.PayloadHex, VectorLoader.ToHex(decoded.Encode()));
        }
    }
}
