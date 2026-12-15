// LocalServer.cs - server palsu yang berjalan DI DALAM proses game (Angel Stone RPG 5.3.2).
// Target: net35 (kompatibel dengan Unity Mono lama). Jangan pakai async/await, LINQ berat, dll.
//
// Isi:
//   1. HTTP mini-server (auth, daftar world, waktu, notice)  -> sudah diisi sesuai skema asli.
//   2. TCP server paket game (loadbalancer + gateway + game) -> kerangka: framing, XOR, logging.
//      Paket yang belum dikenali CUMA dicatat ke log; isi balasannya kita lengkapi bertahap.
//
// Log ditulis ke:
//   /storage/emulated/0/Android/data/com.fincon.angelstone/files/localserver.log
// dan juga ke logcat (tag "Unity") lewat UnityEngine.Debug.Log (via reflection).

using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Threading;

public static class LocalServer
{
    // Port web asli milik klien (auth.playfincon.com:xxxx / dev.angelstone.net:8611) + port CDN palsu.
    static readonly int[] HttpPorts = { 44303, 8103, 8403, 8603, 8610, 8611, 8080 };
    const int CdnPort = 8080;
    const int GamePort = 9100;
    const string HostAddr = "127.0.0.1";
    const long AccountNo = 10001;

    static bool started;
    static readonly object startLock = new object();
    static readonly object logLock = new object();
    static string logPath;
    static string cacheDir;
    static MethodInfo unityLog;

    // ------------------------------------------------------------------ entry point
    public static void Start()
    {
        lock (startLock)
        {
            if (started) return;
            started = true;
        }
        try
        {
            InitLog();
            Log("LocalServer starting");
            for (int i = 0; i < HttpPorts.Length; i++) StartHttp(HttpPorts[i]);
            StartGame(GamePort);
            Log("LocalServer ready");
        }
        catch (Exception e)
        {
            Log("LocalServer.Start failed: " + e);
        }
    }

    // ------------------------------------------------------------------ logging
    static void InitLog()
    {
        try
        {
            string dir = "/storage/emulated/0/Android/data/com.fincon.angelstone/files";
            Directory.CreateDirectory(dir);
            logPath = Path.Combine(dir, "localserver.log");
            cacheDir = Path.Combine(dir, "cdncache");
            Directory.CreateDirectory(cacheDir);
        }
        catch { logPath = null; }
        try
        {
            Type t = Type.GetType("UnityEngine.Debug, UnityEngine");
            if (t != null) unityLog = t.GetMethod("Log", new Type[] { typeof(object) });
        }
        catch { unityLog = null; }
    }

    public static void Log(string msg)
    {
        string line = DateTime.Now.ToString("HH:mm:ss.fff", CultureInfo.InvariantCulture) + " [LS] " + msg;
        try { if (unityLog != null) unityLog.Invoke(null, new object[] { line }); } catch { }
        if (logPath == null) return;
        try
        {
            lock (logLock) { File.AppendAllText(logPath, line + "\n"); }
        }
        catch { }
    }

    static string Hex(byte[] b, int max)
    {
        if (b == null || b.Length == 0) return "";
        int n = Math.Min(b.Length, max);
        string s = BitConverter.ToString(b, 0, n);
        return b.Length > n ? s + "...(" + b.Length + "B)" : s;
    }

    // ================================================================== HTTP
    class HttpState { public TcpClient Client; public int Port; }

    static void StartHttp(int port)
    {
        TcpListener l = new TcpListener(IPAddress.Loopback, port);
        l.Start();
        Thread t = new Thread(delegate ()
        {
            for (; ; )
            {
                TcpClient c = null;
                try { c = l.AcceptTcpClient(); }
                catch { Thread.Sleep(50); continue; }
                HttpState st = new HttpState();
                st.Client = c;
                st.Port = port;
                ThreadPool.QueueUserWorkItem(HandleHttp, st);
            }
        });
        t.IsBackground = true;
        t.Start();
        Log("HTTP listening on " + port);
    }

    static void HandleHttp(object state)
    {
        HttpState st = (HttpState)state;
        TcpClient c = st.Client;
        try
        {
            c.ReceiveTimeout = 8000;
            c.SendTimeout = 8000;
            NetworkStream ns = c.GetStream();

            // --- baca header sampai \r\n\r\n
            MemoryStream head = new MemoryStream();
            int hs = 0; // 0:-  1:\r  2:\r\n  3:\r\n\r  4:selesai
            while (head.Length < 32768)
            {
                int b = ns.ReadByte();
                if (b < 0) break;
                head.WriteByte((byte)b);
                if (b == 13 && (hs == 0 || hs == 2)) hs++;
                else if (b == 10 && (hs == 1 || hs == 3)) hs++;
                else hs = (b == 13) ? 1 : 0;
                if (hs == 4) break;
            }
            string headStr = Encoding.UTF8.GetString(head.ToArray());
            string[] lines = headStr.Split(new string[] { "\r\n" }, StringSplitOptions.None);
            if (lines.Length == 0 || lines[0].Length == 0) return;
            string[] rl = lines[0].Split(' ');
            string method = rl.Length > 0 ? rl[0] : "GET";
            string target = rl.Length > 1 ? rl[1] : "/";

            int contentLength = 0;
            for (int i = 1; i < lines.Length; i++)
            {
                if (lines[i].ToLowerInvariant().StartsWith("content-length:"))
                {
                    int.TryParse(lines[i].Substring(15).Trim(), out contentLength);
                }
            }
            byte[] body = new byte[0];
            if (contentLength > 0 && contentLength < 1048576)
            {
                body = new byte[contentLength];
                int got = 0;
                while (got < contentLength)
                {
                    int r = ns.Read(body, got, contentLength - got);
                    if (r <= 0) break;
                    got += r;
                }
            }
            string bodyStr = Encoding.UTF8.GetString(body);

            int status;
            string ctype = "application/json; charset=utf-8";
            byte[] payload;
            if (st.Port == CdnPort)
            {
                payload = Cdn(target, out status, out ctype);
            }
            else
            {
                string json = Route(st.Port, method, target, bodyStr, out status);
                payload = Encoding.UTF8.GetBytes(json);
            }

            string statusText = status == 200 ? "OK" : (status == 404 ? "Not Found" : "Error");
            string hdr = "HTTP/1.1 " + status + " " + statusText + "\r\n" +
                         "Content-Type: " + ctype + "\r\n" +
                         "Content-Length: " + payload.Length + "\r\n" +
                         "Connection: close\r\n\r\n";
            byte[] hb = Encoding.ASCII.GetBytes(hdr);
            ns.Write(hb, 0, hb.Length);
            ns.Write(payload, 0, payload.Length);
            ns.Flush();
        }
        catch (Exception e)
        {
            Log("HTTP error: " + e.Message);
        }
        finally
        {
            try { c.Close(); } catch { }
        }
    }

    static string D(string inner) { return "{\"data\":" + inner + "}"; }

    static string Iso(DateTime t)
    {
        return t.ToString("yyyy-MM-dd'T'HH:mm:ss", CultureInfo.InvariantCulture);
    }

    static string WorldJson(int worldNo)
    {
        return "{\"world_no\":" + worldNo + ",\"host_address\":\"" + HostAddr + "\",\"host_port\":" + GamePort +
               ",\"ready\":true,\"maintenance\":false,\"maintenance_end_time\":\"2000-01-01T00:00:00\"}";
    }

    static string Route(int port, string method, string target, string body, out int status)
    {
        status = 200;
        string path = target;
        int q = path.IndexOf('?');
        if (q >= 0) path = path.Substring(0, q);
        // klien meniru PUT/DELETE lewat POST ke  <path>/action/<METHOD>
        int a = path.IndexOf("/action/");
        if (a >= 0) path = path.Substring(0, a);
        if (path.Length > 1 && path.EndsWith("/")) path = path.Substring(0, path.Length - 1);

        Log("HTTP " + port + " " + method + " " + target + (body.Length > 0 ? "  body=" + (body.Length > 300 ? body.Substring(0, 300) + "..." : body) : ""));

        if (path == "/api/v1/system/time")
        {
            DateTime n = DateTime.Now;
            return D("{\"year\":" + n.Year + ",\"month\":" + n.Month + ",\"day\":" + n.Day +
                     ",\"hour\":" + n.Hour + ",\"minute\":" + n.Minute + ",\"second\":" + n.Second +
                     ",\"offset\":0,\"date_time\":\"" + Iso(n) + "\"}");
        }
        if (path.StartsWith("/api/v1/oauth/accounts"))
        {
            if (path.EndsWith("/token"))
                return D("{\"access_token\":\"local-token\"}");
            return D("{}");
        }
        if (path == "/api/v1/oauth/info")
        {
            long exp = (long)(DateTime.UtcNow.AddYears(1) - new DateTime(1970, 1, 1)).TotalSeconds;
            return D("{\"app_id\":1,\"is_valid\":true,\"application\":\"angelstone\",\"account_id\":" + AccountNo +
                     ",\"user_id\":\"local\",\"expires_at\":" + exp + ",\"role_no\":1,\"authorities\":[]}");
        }
        if (path.StartsWith("/api/v1/credentials/apps/"))
            return D("{\"account_no\":" + AccountNo + ",\"credentials\":1,\"account_id\":\"local\"}");
        if (path.StartsWith("/api/v1/accounts/") && path.EndsWith("/block"))
            return D("{\"account_blocks\":[]}");
        if (path.StartsWith("/api/v1/links/"))
            return D("{\"account_no\":" + AccountNo + ",\"credentials\":1,\"linkcode\":\"LOCAL\"}");
        if (path.StartsWith("/api/v1/connections/apps/") && path.EndsWith("/last"))
            return D("{\"world_no\":1}");
        if (path.StartsWith("/api/v1/servers/apps/"))
        {
            if (path.EndsWith("/loadbalancers"))
                return D("{\"worlds\":[" + WorldJson(1) + "]}");
            if (path.EndsWith("/loadbalancer"))
                return D(WorldJson(ParseWorldNo(path)));
            if (path.EndsWith("/maintenance"))
                return D("{\"progress\":false,\"end_time\":\"2000-01-01T00:00:00\"}");
        }
        if (path.IndexOf("Board/Notice/CheckNewNotice") >= 0)
            return D("{\"NewNoticeNo\":0}");
        if (path.IndexOf("InGame/NoticeList") >= 0)
            return D("{\"NoticeMessage\":\"\"}");

        Log("HTTP UNHANDLED: " + method + " " + target);
        return D("{}");
    }

    // ---------------------------------------------------------------- CDN
    const string RealCdn = "http://cdn.fincongames.com";

    static string VersionTxt()
    {
        // Salinan "ver" bawaan APK, tapi semua alamat server diarahkan ke 127.0.0.1.
        string[] lines = new string[] {
            "version=Android,1.0.0,ver.txt",
            "version=IOS,1.0.0,ver.txt",
            "version=Xsolla,1.0.0,ver.txt",
            "",
            "link_android=https://play.google.com/store/apps/details?id=com.fincon.angelstone",
            "link_ios=https://itunes.apple.com/app/angel-stone/id926717230?mt=8",
            "link_xsolla=https://play.google.com/store/apps/details?id=com.fincon.angelstone",
            "",
            "cdn=http://127.0.0.1:8080/AngelStone/re/",
            "data_cdn=http://127.0.0.1:8080/AngelStone/data/",
            "",
            "notice=http://127.0.0.1:8603/Board/Notice/BoardList/",
            "web_url=http://127.0.0.1:8610/",
            "web_url2=http://127.0.0.1:8611/",
            "",
            "terms_url=https://fincongames.com/angel-stone/",
            "terms_kor_url=http://127.0.0.1:8080/AngelStone/Terms/",
            "cs_url=http://support.fincongames.com/hc/",
            "",
            "auth_base_address=http://127.0.0.1:44303",
            "server_manager_base_address=http://127.0.0.1:8103",
            "relay_base_address=http://127.0.0.1:8403",
            "board_base_address=http://127.0.0.1:8603",
            "",
            "skip_key=113,119,127,123,124,134,93,81,85,89",
            "",
            "community_web_url_1=GT_Forum,WebView,Exclude,KR,https://discordapp.com/invite/g9k42u3",
            "community_web_url_2=GT_Facebook,WebView,Include,All,https://facebook.com/AngelStoneGame",
            "community_web_url_3=GT_Cafe_KR,WebView,Include,KR,http://cafe.naver.com/angelstonegame",
            ""
        };
        return string.Join("\r\n", lines);
    }

    static byte[] Cdn(string target, out int status, out string ctype)
    {
        status = 200;
        ctype = "application/octet-stream";
        string path = target;
        string query = "";
        int q = path.IndexOf('?');
        if (q >= 0) { query = path.Substring(q); path = path.Substring(0, q); }
        Log("CDN GET " + target);

        if (path.EndsWith("/version.txt", StringComparison.OrdinalIgnoreCase))
        {
            ctype = "text/plain; charset=utf-8";
            return Encoding.UTF8.GetBytes(VersionTxt());
        }

        string cacheFile = null;
        if (cacheDir != null)
            cacheFile = Path.Combine(cacheDir, path.TrimStart('/').Replace("/", "__"));
        try
        {
            if (cacheFile != null && File.Exists(cacheFile))
            {
                byte[] cached = File.ReadAllBytes(cacheFile);
                Log("CDN cache hit " + path + " (" + cached.Length + "B)");
                return cached;
            }
        }
        catch (Exception e) { Log("CDN cache read error: " + e.Message); }

        try
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(RealCdn + path + query);
            req.Method = "GET";
            req.Timeout = 20000;
            req.ReadWriteTimeout = 60000;
            using (WebResponse resp = req.GetResponse())
            using (Stream rs = resp.GetResponseStream())
            {
                MemoryStream ms = new MemoryStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = rs.Read(buf, 0, buf.Length)) > 0) ms.Write(buf, 0, n);
                byte[] data = ms.ToArray();
                Log("CDN upstream OK " + path + " (" + data.Length + "B)");
                try { if (cacheFile != null) File.WriteAllBytes(cacheFile, data); } catch { }
                return data;
            }
        }
        catch (Exception e)
        {
            Log("CDN upstream FAIL " + path + " : " + e.Message);
            status = 404;
            return Encoding.UTF8.GetBytes("{}");
        }
    }

    static int ParseWorldNo(string path)
    {
        // /api/v1/servers/apps/{app}/worlds/{n}/loadbalancer
        int i = path.IndexOf("/worlds/");
        if (i < 0) return 1;
        string rest = path.Substring(i + 8);
        int s = rest.IndexOf('/');
        if (s > 0) rest = rest.Substring(0, s);
        int n;
        return int.TryParse(rest, out n) ? n : 1;
    }

    // ================================================================== GAME TCP
    // Format paket (dari fcPacketBase / fcNetClient.SendPacket):
    //   [0..1] ukuran TOTAL paket (uint16 LE, termasuk 5 byte header)
    //   [2..3] tipe paket (uint16 LE)
    //   [4]    kunci XOR; klien->server: byte ke-5 dst di-XOR dengan kunci ini
    //   [5..]  body

    static void StartGame(int port)
    {
        TcpListener l = new TcpListener(IPAddress.Loopback, port);
        l.Start();
        Thread t = new Thread(delegate ()
        {
            for (; ; )
            {
                TcpClient c = null;
                try { c = l.AcceptTcpClient(); }
                catch { Thread.Sleep(50); continue; }
                TcpClient cc = c;
                Thread ct = new Thread(delegate () { GameSession(cc); });
                ct.IsBackground = true;
                ct.Start();
            }
        });
        t.IsBackground = true;
        t.Start();
        Log("GAME TCP listening on " + port);
    }

    static bool ReadExact(NetworkStream ns, byte[] buf, int count)
    {
        int got = 0;
        while (got < count)
        {
            int r = ns.Read(buf, got, count - got);
            if (r <= 0) return false;
            got += r;
        }
        return true;
    }

    public static byte[] MakePacket(ushort type, byte[] body)
    {
        if (body == null) body = new byte[0];
        int size = 5 + body.Length;
        byte[] p = new byte[size];
        p[0] = (byte)(size & 0xFF);
        p[1] = (byte)((size >> 8) & 0xFF);
        p[2] = (byte)(type & 0xFF);
        p[3] = (byte)((type >> 8) & 0xFF);
        p[4] = 0; // tidak dienkripsi
        Buffer.BlockCopy(body, 0, p, 5, body.Length);
        return p;
    }

    static void GameSession(TcpClient c)
    {
        string who = "?";
        try { who = c.Client.RemoteEndPoint.ToString(); } catch { }
        Log("GAME connect from " + who);
        try
        {
            NetworkStream ns = c.GetStream();
            byte[] hdr = new byte[5];
            for (; ; )
            {
                if (!ReadExact(ns, hdr, 5)) break;
                int size = hdr[0] | (hdr[1] << 8);
                ushort type = (ushort)(hdr[2] | (hdr[3] << 8));
                byte key = hdr[4];
                if (size < 5) { Log("GAME bad size " + size); break; }
                byte[] body = new byte[size - 5];
                if (body.Length > 0 && !ReadExact(ns, body, body.Length)) break;
                if (key != 0)
                    for (int i = 0; i < body.Length; i++) body[i] = (byte)(body[i] ^ key);

                List<byte[]> replies = HandleGamePacket(type, body);
                if (replies != null)
                {
                    for (int i = 0; i < replies.Count; i++)
                    {
                        byte[] r = replies[i];
                        ns.Write(r, 0, r.Length);
                    }
                    ns.Flush();
                }
            }
        }
        catch (Exception e)
        {
            Log("GAME session error: " + e.Message);
        }
        finally
        {
            try { c.Close(); } catch { }
            Log("GAME disconnect " + who);
        }
    }

    // Di sinilah paket game ditangani. Tambah case baru tiap kali log menunjukkan paket baru.
    static List<byte[]> HandleGamePacket(ushort type, byte[] body)
    {
        Log("GAME <- type=0x" + type.ToString("x4") + " (" + type + ") bodyLen=" + body.Length + " hex=" + Hex(body, 96));
        List<byte[]> outList = new List<byte[]>();
        switch (type)
        {
            case 0x277b: // Packet_KeepAliveReq -> Packet_KeepAliveAck (body kosong; belum diverifikasi)
                outList.Add(MakePacket(0x277c, null));
                Log("GAME -> KeepAliveAck");
                break;

            // TODO (iterasi berikut, berdasarkan log):
            // case 0x2779: // Packet_CheckCredentialsReq  -> 0x277a CheckCredentialsAck
            // case 0x4a3c: // Packet_GetGatewayInfoReq    -> 0x4a3d GetGatewayInfoAck (ip/port gateway)
            // case 0x2775: // Packet_PlayerLoginReq       -> 0x2776 PlayerLoginAck
            default:
                Log("GAME UNHANDLED type=0x" + type.ToString("x4"));
                break;
        }
        return outList;
    }
}
