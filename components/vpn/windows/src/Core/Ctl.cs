using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace GlassVpn.Core;

/// <summary>glassvpnctl: the service's control pipe from a terminal. It lives in the service's
/// exe (GlassVpnService.exe --ctl …, wrapped by glassvpnctl.cmd) instead of carrying a second
/// copy of .NET.</summary>
public static class Ctl
{
    const string Usage = """
        glassvpnctl status | connect [name] | disconnect | servers | ping
                    subs | add <url-or-vless> (- reads stdin) | update | remove-sub <index> | remove-key <name>
                    settings | set autoconnect|fallback_direct <true|false> | set vpn_only|direct_apps <a,b,c>
                    export <file.gvpn> | import <file.gvpn> (password is asked without echo)
                    logs [service|sing-box|xray] [lines]
        """;

    public static int Run(string[] args)
    {
        Console.OutputEncoding = new UTF8Encoding(false);
        if (args.Length == 0 || args[0] is "-h" or "--help" or "help")
        {
            Console.WriteLine(Usage);
            return 0;
        }

        if (args[0] is "export" or "import")
            return PortableFile(args);

        var req = new JsonObject { ["cmd"] = args[0] };
        switch (args)
        {
            case ["connect", var name]:
                req["name"] = name;
                break;
            case ["add", "-"]:
                req["text"] = Console.In.ReadToEnd();
                break;
            case ["add", .. var rest]:
                req["text"] = string.Join('\n', rest);
                break;
            case ["remove-sub", var i]:
                req["index"] = int.Parse(i);
                break;
            case ["remove-key", var key]:
                req["name"] = key;
                break;
            case ["set", "autoconnect" or "fallback_direct", var v]:
                req[args[1]] = bool.Parse(v);
                break;
            case ["set", "vpn_only" or "direct_apps", var v]:
                req[args[1]] = new JsonArray([.. v.Split(',').Select(x => (JsonNode)x.Trim())]);
                break;
            case ["set", ..]:
                Console.Error.WriteLine(Usage);
                return 2;
            case ["logs", .. var l]:
                if (l.Length > 0)
                    req["name"] = l[0];
                if (l.Length > 1)
                    req["lines"] = int.Parse(l[1]);
                break;
        }

        try
        {
            using var c = new IpcClient();
            var reply = c.CallAsync(req).GetAwaiter().GetResult();
            if (reply["text"] is JsonValue t && args[0] == "logs")
                Console.WriteLine((string?)t);
            else
                Console.WriteLine(reply.ToJsonString(new JsonSerializerOptions
                {
                    WriteIndented = true, Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
                }));
            return (bool?)reply["ok"] == true ? 0 : 1;
        }
        catch (Exception e) when (e is TimeoutException or IOException or UnauthorizedAccessException)
        {
            Console.Error.WriteLine($"Glass VPN service: {e.Message}");
            return 3;
        }
    }

    static int PortableFile(string[] args)
    {
        if (args.Length != 2)
        {
            Console.Error.WriteLine(Usage);
            return 2;
        }
        try
        {
            var password = ReadPassword("Пароль: ");
            if (password.Length < 8)
            {
                Console.Error.WriteLine("Пароль должен содержать не меньше 8 символов");
                return 2;
            }
            if (args[0] == "export" && password != ReadPassword("Повторите пароль: "))
            {
                Console.Error.WriteLine("Пароли не совпадают");
                return 2;
            }
            var req = new JsonObject { ["cmd"] = args[0], ["password"] = password };
            if (args[0] == "import")
            {
                if (new FileInfo(args[1]).Length > 4 * 1024 * 1024)
                    throw new InvalidDataException("Файл конфигурации слишком большой");
                req["data"] = File.ReadAllText(args[1]);
            }
            using var client = new IpcClient();
            var reply = client.CallAsync(req).GetAwaiter().GetResult();
            if ((bool?)reply["ok"] != true)
            {
                Console.Error.WriteLine((string?)reply["error"] ?? "Ошибка переноса");
                return 1;
            }
            if (args[0] == "export")
                File.WriteAllText(args[1], (string?)reply["data"] ?? "");
            Console.WriteLine(args[0] == "export" ? "Конфигурация сохранена" : "Конфигурация импортирована");
            return 0;
        }
        catch (Exception e) when (e is TimeoutException or IOException or UnauthorizedAccessException or InvalidDataException)
        {
            Console.Error.WriteLine($"Glass VPN: {e.Message}");
            return 3;
        }
    }

    static string ReadPassword(string prompt)
    {
        Console.Error.Write(prompt);
        var password = new StringBuilder();
        while (Console.ReadKey(intercept: true) is { Key: not ConsoleKey.Enter } key)
        {
            if (key.Key == ConsoleKey.Backspace && password.Length > 0)
                password.Length--;
            else if (!char.IsControl(key.KeyChar))
                password.Append(key.KeyChar);
        }
        Console.Error.WriteLine();
        return password.ToString();
    }
}
