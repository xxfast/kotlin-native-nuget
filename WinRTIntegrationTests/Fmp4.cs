using System.Buffers.Binary;
using System.Text;

namespace WinRTIntegrationTests;

/// <summary>
/// The smallest fragmented MP4 init segment Windows accepts: one 320x180 H.264 track and no
/// samples. Without a readable one Windows gives a DASH stream up after the init segment
/// (<c>0xC00D3E8C</c>) and never asks for a media segment.
/// </summary>
internal static class Fmp4
{
    private static readonly byte[] SequenceParameters = [0x67, 0x42, 0xC0, 0x1E, 0xDA, 0x05, 0x06, 0x7E, 0x74];
    private static readonly byte[] PictureParameters = [0x68, 0xCE, 0x3C, 0x80];
    private static readonly byte[] Identity = Words(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000);

    public static byte[] Init()
    {
        byte[] codec = Box(
            "avcC",
            [1, 0x42, 0xC0, 0x1E, 0xFF, 0xE1],
            Shorts((ushort)SequenceParameters.Length),
            SequenceParameters,
            [1],
            Shorts((ushort)PictureParameters.Length),
            PictureParameters);
        byte[] sample = Box(
            "avc1",
            new byte[6],
            Shorts(1),
            new byte[16],
            Shorts(320, 180),
            Words(0x480000, 0x480000, 0),
            Shorts(1),
            new byte[32],
            Shorts(0x18, 0xFFFF),
            codec);
        byte[] table = Box(
            "stbl",
            Box("stsd", Words(0, 1), sample),
            Box("stts", Words(0, 0)),
            Box("stsc", Words(0, 0)),
            Box("stsz", Words(0, 0, 0)),
            Box("stco", Words(0, 0)));
        byte[] media = Box(
            "mdia",
            Box("mdhd", Words(0, 0, 0, 1000, 0), Shorts(0x55C4, 0)),
            Box("hdlr", Words(0, 0), Encoding.ASCII.GetBytes("vide"), Words(0, 0, 0), new byte[1]),
            Box(
                "minf",
                Box("vmhd", Words(1, 0, 0)),
                Box("dinf", Box("dref", Words(0, 1), Box("url ", Words(1)))),
                table));
        byte[] trackHeader = Box(
            "tkhd",
            Words(3, 0, 0, 1, 0, 0, 0, 0),
            Shorts(0, 0, 0, 0),
            Identity,
            Words(320 << 16, 180 << 16));
        byte[] movieHeader = Box(
            "mvhd",
            Words(0, 0, 0, 1000, 0, 0x10000),
            Shorts(0x100, 0),
            Words(0, 0),
            Identity,
            new byte[24],
            Words(2));

        return
        [
            .. Box("ftyp", Encoding.ASCII.GetBytes("iso6"), Words(0), Encoding.ASCII.GetBytes("iso6dash")),
            .. Box(
                "moov",
                movieHeader,
                Box("mvex", Box("trex", Words(0, 1, 1, 0, 0, 0))),
                Box("trak", trackHeader, media)),
        ];
    }

    private static byte[] Box(string type, params byte[][] parts)
    {
        byte[] body = parts.SelectMany(part => part).ToArray();
        return [.. Words((uint)body.Length + 8), .. Encoding.ASCII.GetBytes(type), .. body];
    }

    private static byte[] Words(params uint[] values)
    {
        var bytes = new byte[values.Length * 4];
        for (int i = 0; i < values.Length; i++)
        {
            BinaryPrimitives.WriteUInt32BigEndian(bytes.AsSpan(i * 4), values[i]);
        }
        return bytes;
    }

    private static byte[] Shorts(params ushort[] values)
    {
        var bytes = new byte[values.Length * 2];
        for (int i = 0; i < values.Length; i++)
        {
            BinaryPrimitives.WriteUInt16BigEndian(bytes.AsSpan(i * 2), values[i]);
        }
        return bytes;
    }
}
