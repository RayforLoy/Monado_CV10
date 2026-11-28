// SPDX-License-Identifier: BSL-1.0
using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using Nefarius.ViGEm.Client.Targets.Xbox360;

internal static class Receiver
{
    const int Port = 41860;
    const int PayloadLength = 20;
    static byte[] RandomBytes(int count)
    {
        byte[] value = new byte[count];
        using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(value);
        return value;
    }

    static byte[] PairingKey()
    {
        var dir = Directory.CreateDirectory(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MonadoCV10"));
        var path = Path.Combine(dir.FullName, "gamepad.key");
        if (File.Exists(path)) return ProtectedData.Unprotect(File.ReadAllBytes(path), null, DataProtectionScope.CurrentUser);
        var key = RandomBytes(16);
        var sealedKey = ProtectedData.Protect(key, null, DataProtectionScope.CurrentUser);
        using (var file = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            file.Write(sealedKey, 0, sealedKey.Length);
        return key;
    }

    static bool PrivateAddress(IPAddress ip)
    {
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = ip.GetAddressBytes();
        return b[0] == 10 || (b[0] == 192 && b[1] == 168) || (b[0] == 172 && b[1] >= 16 && b[1] <= 31);
    }

    static void ReadFully(Stream stream, byte[] buffer)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int n = stream.Read(buffer, offset, buffer.Length - offset);
            if (n == 0) throw new EndOfStreamException();
            offset += n;
        }
    }

    static bool Valid(byte[] packet, byte[] challenge, HMACSHA256 mac, ulong previous)
    {
        if (packet.Length != 52 || BitConverter.ToUInt64(packet, 0) <= previous) return false;
        var signed = new byte[challenge.Length + PayloadLength];
        Buffer.BlockCopy(challenge, 0, signed, 0, challenge.Length);
        Buffer.BlockCopy(packet, 0, signed, challenge.Length, PayloadLength);
        var expected = mac.ComputeHash(signed);
        int diff = 0;
        for (int i = 0; i < expected.Length; i++) diff |= expected[i] ^ packet[PayloadLength + i];
        return diff == 0;
    }

    static void Submit(IXbox360Controller pad, byte[] p)
    {
        pad.SetButtonsFull((ushort)(BitConverter.ToUInt16(p, 8) & 0xf3ff));
        pad.SetSliderValue(Xbox360Slider.LeftTrigger, p[10]);
        pad.SetSliderValue(Xbox360Slider.RightTrigger, p[11]);
        pad.SetAxisValue(Xbox360Axis.LeftThumbX, BitConverter.ToInt16(p, 12));
        pad.SetAxisValue(Xbox360Axis.LeftThumbY, BitConverter.ToInt16(p, 14));
        pad.SetAxisValue(Xbox360Axis.RightThumbX, BitConverter.ToInt16(p, 16));
        pad.SetAxisValue(Xbox360Axis.RightThumbY, BitConverter.ToInt16(p, 18));
        pad.SubmitReport();
    }

    static void Session(TcpClient client, byte[] key)
    {
        client.NoDelay = true;
        client.ReceiveTimeout = 1200;
        client.SendTimeout = 1200;
        var nonce = RandomBytes(32);
        byte[] p = new byte[52];
        using (var stream = client.GetStream())
        using (var mac = new HMACSHA256(key))
        {
            stream.Write(nonce, 0, nonce.Length);
            ReadFully(stream, p);
            if (!Valid(p, nonce, mac, 0)) return;
            using (var bus = new ViGEmClient())
            {
                var pad = bus.CreateXbox360Controller();
                pad.AutoSubmitReport = false;
                pad.Connect();
                try
                {
                    Console.WriteLine("Xbox 360 controller connected.");
                    do
                    {
                        Submit(pad, p);
                        ulong serial = BitConverter.ToUInt64(p, 0);
                        ReadFully(stream, p);
                        if (!Valid(p, nonce, mac, serial)) break;
                    } while (true);
                }
                finally
                {
                    try { pad.ResetReport(); pad.SubmitReport(); }
                    finally { pad.Disconnect(); }
                    Console.WriteLine("Controller released.");
                }
            }
        }
    }

    static byte[] Hex(string s)
    {
        return Enumerable.Range(0, s.Length / 2).Select(i => Convert.ToByte(s.Substring(2 * i, 2), 16)).ToArray();
    }

    static int SelfTest()
    {
        var packet = Hex("0100000000000000119007f00180ff7f2efb2a0078a09deb74dcb1216ae3d4563ea5a292933ae9772b472301f65ff0dfc2c2d00a");
        var nonce = Enumerable.Range(0, 32).Select(i => (byte)i).ToArray();
        using (var mac = new HMACSHA256(nonce.Take(16).ToArray()))
        {
            if (!Valid(packet, nonce, mac, 0) || Valid(packet, nonce, mac, 1)) return 1;
            nonce[0] ^= 1;
            if (Valid(packet, nonce, mac, 0)) return 1;
            nonce[0] ^= 1;
            packet[10] ^= 1;
            if (Valid(packet, nonce, mac, 0)) return 1;
        }
        Console.WriteLine("Protocol fixture passed (little endian, authentication, replay and tamper rejection).");
        return 0;
    }

    public static int Main(string[] args)
    {
        try
        {
            if (args.Length == 1 && args[0] == "--self-test") return SelfTest();
            var ips = NetworkInterface.GetAllNetworkInterfaces().Where(n => n.OperationalStatus == OperationalStatus.Up)
                .SelectMany(n => n.GetIPProperties().UnicastAddresses).Select(a => a.Address).Where(PrivateAddress).Distinct().ToArray();
            if (ips.Length == 0) throw new InvalidOperationException("Connect the PC to a private IPv4 LAN first.");
            IPAddress selected = ips[0];
            if (ips.Length > 1)
            {
                for (int i = 0; i < ips.Length; i++) Console.WriteLine("{0}. {1}", i + 1, ips[i]);
                Console.Write("Select the network shared with the phone [1]: ");
                var input = Console.ReadLine();
                if (!String.IsNullOrWhiteSpace(input)) selected = ips[int.Parse(input) - 1];
            }
            var key = PairingKey();
            var listener = new TcpListener(selected, Port);
            listener.Start(2);
            Console.WriteLine("Monado CV10 | Settings > Controllers > Pair streaming PC");
            Console.WriteLine("PC: {0}   Key: {1}", selected, BitConverter.ToString(key).Replace("-", ""));
            Console.WriteLine("Leave this window open while playing. Press Ctrl+C to exit.");
            while (true)
            {
                using (var c = listener.AcceptTcpClient())
                {
                    if (!PrivateAddress(((IPEndPoint)c.Client.RemoteEndPoint).Address)) continue;
                    try { Session(c, key); }
                    catch (IOException) { }
                    catch (Exception e) { Console.Error.WriteLine(e.Message + "   Driver: https://github.com/nefarius/ViGEmBus/releases"); }
                }
            }
        }
        catch (Exception e) { Console.Error.WriteLine(e.Message); return 1; }
    }
}
