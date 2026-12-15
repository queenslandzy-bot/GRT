// Patcher.cs - dijalankan oleh GitHub Actions (net8.0 + Mono.Cecil).
//
// Yang dilakukan:
//   1. Semua string alamat server asli di Assembly-CSharp.dll diarahkan ke 127.0.0.1
//      (port aslinya dipertahankan, jadi LocalServer cukup listen di port yang sama).
//   2. Di awal method yang menginisialisasi CDN (scene login), disuntik:  LocalServer.Start();
//   3. LocalServer.dll disalin ke folder Managed.
//
// Pemakaian:  Patcher <folderManaged> <LocalServer.dll> <folderOutput>

using System;
using System.IO;
using System.Linq;
using Mono.Cecil;
using Mono.Cecil.Cil;

static class Program
{
    static string Map(string s)
    {
        const string auth = "http://auth.playfincon.com:";
        const string dev = "http://dev.angelstone.net:";
        if (s.StartsWith(auth)) return "http://127.0.0.1:" + s.Substring(auth.Length);
        if (s.StartsWith(dev)) return "http://127.0.0.1:" + s.Substring(dev.Length);
        if (s.StartsWith("http://cdn.fincongames.com/") || s.StartsWith("https://cdn.fincongames.com/"))
            return "http://127.0.0.1:8080/" + s.Substring(s.IndexOf(".com/") + 5);
        if (s == "auth.playfincon.com") return "127.0.0.1";
        return null;
    }

    static int Main(string[] args)
    {
        if (args.Length < 3)
        {
            Console.Error.WriteLine("usage: Patcher <managedDir> <LocalServer.dll> <outDir>");
            return 1;
        }
        string managed = args[0], lsPath = args[1], outDir = args[2];
        Directory.CreateDirectory(outDir);

        var resolver = new DefaultAssemblyResolver();
        resolver.AddSearchDirectory(managed);
        var main = ModuleDefinition.ReadModule(
            Path.Combine(managed, "Assembly-CSharp.dll"),
            new ReaderParameters { AssemblyResolver = resolver });

        var ls = ModuleDefinition.ReadModule(lsPath);
        var lsType = ls.GetType("LocalServer");
        if (lsType == null) { Console.Error.WriteLine("class LocalServer tidak ditemukan"); return 2; }
        var startDef = lsType.Methods.First(m => m.Name == "Start" && m.Parameters.Count == 0);
        var startRef = main.ImportReference(startDef);

        int replaced = 0;
        MethodDefinition boot = null;

        foreach (var type in main.GetTypes())
        {
            foreach (var m in type.Methods)
            {
                if (!m.HasBody) continue;
                foreach (var ins in m.Body.Instructions)
                {
                    if (ins.OpCode != OpCodes.Ldstr) continue;
                    var s = (string)ins.Operand;
                    var n = Map(s);
                    if (n == null || n == s) continue;
                    Console.WriteLine("  {0}::{1}  {2}  ->  {3}", type.Name, m.Name, s, n);
                    if (boot == null && s.StartsWith("http://cdn.fincongames.com/AngelStone/")) boot = m;
                    ins.Operand = n;
                    replaced++;
                }
            }
        }
        Console.WriteLine("string diganti: " + replaced);

        if (boot == null)
        {
            Console.Error.WriteLine("method bootstrap (init CDN) tidak ditemukan");
            return 3;
        }
        Console.WriteLine("bootstrap: {0}::{1}", boot.DeclaringType.FullName, boot.Name);

        var il = boot.Body.GetILProcessor();
        var first = boot.Body.Instructions[0];
        il.InsertBefore(first, il.Create(OpCodes.Call, startRef));

        main.Write(Path.Combine(outDir, "Assembly-CSharp.dll"));
        File.Copy(lsPath, Path.Combine(outDir, "LocalServer.dll"), true);
        Console.WriteLine("selesai -> " + outDir);
        return 0;
    }
}
