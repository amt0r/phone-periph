using System.IO;
using System.Windows.Media.Imaging;
using QRCoder;

namespace PhonePeriph.Agent.UI;

internal static class QrImageHelper
{
    public static BitmapImage CreateQrBitmapImage(string payloadUri, int pixelsPerModule = 10)
    {
        using var qrGen = new QRCodeGenerator();
        using var qrData = qrGen.CreateQrCode(payloadUri, QRCodeGenerator.ECCLevel.M);
        using var qrPng = new PngByteQRCode(qrData);
        byte[] pngBytes = qrPng.GetGraphic(pixelsPerModule);

        using var ms = new MemoryStream(pngBytes);
        var image = new BitmapImage();
        image.BeginInit();
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.StreamSource = ms;
        image.EndInit();
        image.Freeze();
        return image;
    }
}
