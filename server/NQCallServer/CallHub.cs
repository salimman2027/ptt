using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading.Channels;
using Microsoft.Extensions.Options;

namespace NQCallServer;

/// <summary>
/// Real-time hub: authenticates employees (standalone store), broadcasts presence,
/// relays signaling (JSON text frames) and audio (binary frames) between connected devices.
/// Everything runs over a single WebSocket on port 443 so it works behind any NAT/firewall
/// and on shared IIS hosting.
/// </summary>
public sealed class CallHub : BackgroundService
{
    private readonly record struct Frame(WebSocketMessageType Type, byte[] Data);

    private sealed class Client
    {
        public int No { get; init; }
        public string Code { get; init; } = "";
        public string Name { get; init; } = "";
        public string Dept { get; init; } = "";
        public string DeviceId { get; init; } = "";
        public string DeviceName { get; init; } = "";
        public WebSocket Ws { get; init; } = null!;
        public DateTime Since { get; } = DateTime.UtcNow;

        // Bounded + DropOldest: a slow receiver never grows latency without limit.
        public Channel<Frame> Out { get; } = Channel.CreateBounded<Frame>(new BoundedChannelOptions(256)
        {
            FullMode = BoundedChannelFullMode.DropOldest,
            SingleReader = true
        });
    }

    private static readonly HashSet<string> LoggedTypes =
        new(StringComparer.Ordinal) { "INVITE", "ACCEPT", "REJECT", "BUSY", "END", "PTT_START", "NOTIFY" };

    private readonly ConcurrentDictionary<int, Client> _clients = new();
    private readonly Channel<EventRow> _events = Channel.CreateUnbounded<EventRow>();
    private readonly ConcurrentDictionary<string, DateTime> _logged = new();
    private readonly Store _repo;
    private readonly CallOptions _o;
    private readonly ILogger<CallHub> _log;
    private volatile IReadOnlyList<Employee> _dir = Array.Empty<Employee>();
    private int _next;

    public CallHub(Store repo, IOptions<CallOptions> o, ILogger<CallHub> log)
    {
        _repo = repo;
        _o = o.Value;
        _log = log;
    }

    public IReadOnlyList<Employee> Directory => _dir;
    public int OnlineCount => _clients.Count;

    public Dictionary<string, string> OnlineByCode() =>
        _clients.Values.GroupBy(c => c.Code, StringComparer.OrdinalIgnoreCase)
            .ToDictionary(g => g.Key, g => g.First().DeviceName, StringComparer.OrdinalIgnoreCase);

    // ------------------------------------------------------------ background work

    protected override async Task ExecuteAsync(CancellationToken ct)
    {
        ReloadDirectory();
        var writer = Task.Run(() => WriteEventsAsync(ct), ct);
        while (!ct.IsCancellationRequested)
        {
            try { _repo.PurgeEvents(keepDays: 180); } catch (Exception ex) { _log.LogWarning(ex, "purge failed"); }
            try { await Task.Delay(TimeSpan.FromHours(12), ct); }
            catch (OperationCanceledException) { break; }
        }
        try { await writer; } catch { /* shutting down */ }
    }

    /// Re-reads the employee list (after admin changes) and pushes presence to everyone.
    public void ReloadDirectory()
    {
        try
        {
            _dir = _repo.LoadEmployees().Where(e => e.IsActive).ToList();
            // Disconnect sessions of employees that were deleted or deactivated.
            foreach (var c in _clients.Values.Where(c => Find(c.Code) is null))
            {
                Enqueue(c, new JsonObject { ["op"] = "kicked", ["reason"] = "تم إيقاف حسابك من المسؤول" });
                c.Out.Writer.TryComplete();
            }
            BroadcastPresence();
        }
        catch (Exception ex)
        {
            _log.LogError(ex, "Loading employees failed");
        }
    }

    private async Task WriteEventsAsync(CancellationToken ct)
    {
        try
        {
            await foreach (var e in _events.Reader.ReadAllAsync(ct))
            {
                try { _repo.LogEvent(e); }
                catch (Exception ex) { _log.LogWarning(ex, "event log failed"); }
            }
        }
        catch (OperationCanceledException) { }
    }

    private Employee? Find(string code) =>
        _dir.FirstOrDefault(e => string.Equals(e.Code, code, StringComparison.OrdinalIgnoreCase));

    // ------------------------------------------------------------ connection lifecycle

    public async Task RunClientAsync(WebSocket ws, CancellationToken ct)
    {
        using var authCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        authCts.CancelAfter(TimeSpan.FromSeconds(15));

        (WebSocketMessageType Type, byte[] Data)? first;
        try { first = await ReceiveAsync(ws, authCts.Token); }
        catch { return; }
        if (first is null || first.Value.Type != WebSocketMessageType.Text) return;

        string code, secret, deviceId, deviceName;
        try
        {
            using var doc = JsonDocument.Parse(first.Value.Data);
            var root = doc.RootElement;
            if (root.GetProperty("op").GetString() != "auth") return;
            code = (root.GetProperty("code").GetString() ?? "").Trim();
            secret = root.GetProperty("secret").GetString() ?? "";
            deviceId = root.TryGetProperty("deviceId", out var d) ? d.GetString() ?? "" : "";
            deviceName = root.TryGetProperty("deviceName", out var dn) ? dn.GetString() ?? "" : "";
        }
        catch { return; }

        Employee? emp;
        try { emp = _repo.VerifyLogin(code, secret); }
        catch (Exception ex) { _log.LogError(ex, "login check failed"); await FailAsync(ws, "تعذر التحقق من البيانات على السيرفر"); return; }
        if (emp is null)
        {
            await Task.Delay(800, ct);   // slow down PIN guessing
            await FailAsync(ws, "كود الموظف أو رمز الدخول غير صحيح");
            return;
        }

        // One active session per employee: a new login replaces the old one.
        foreach (var old in _clients.Values.Where(c => string.Equals(c.Code, emp.Code, StringComparison.OrdinalIgnoreCase)))
        {
            Enqueue(old, new JsonObject { ["op"] = "kicked", ["reason"] = "تم تسجيل الدخول من جهاز آخر" });
            old.Out.Writer.TryComplete();
        }

        var me = new Client
        {
            No = Interlocked.Increment(ref _next),
            Code = emp.Code, Name = emp.Name, Dept = emp.Department,
            DeviceId = deviceId, DeviceName = deviceName, Ws = ws
        };
        _clients[me.No] = me;
        var sender = SendLoopAsync(me, ct);
        Enqueue(me, new JsonObject
        {
            ["op"] = "auth_ok", ["no"] = me.No, ["code"] = me.Code, ["name"] = me.Name, ["dept"] = me.Dept
        });
        BroadcastPresence();
        _log.LogInformation("{Code} connected as #{No}", me.Code, me.No);

        try
        {
            while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                var msg = await ReceiveAsync(ws, ct);
                if (msg is null) break;
                if (msg.Value.Type == WebSocketMessageType.Text) HandleText(me, msg.Value.Data);
                else HandleBinary(me, msg.Value.Data);
            }
        }
        catch (Exception ex) when (ex is WebSocketException or OperationCanceledException) { }
        finally
        {
            _clients.TryRemove(me.No, out _);
            me.Out.Writer.TryComplete();
            BroadcastPresence();
            try { await sender; } catch { }
            _log.LogInformation("{Code} disconnected", me.Code);
        }
    }

    private static async Task FailAsync(WebSocket ws, string reason)
    {
        try
        {
            var bytes = Encoding.UTF8.GetBytes(new JsonObject { ["op"] = "auth_fail", ["reason"] = reason }.ToJsonString());
            await ws.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
            await ws.CloseAsync(WebSocketCloseStatus.PolicyViolation, "auth", CancellationToken.None);
        }
        catch { }
    }

    private static async Task<(WebSocketMessageType Type, byte[] Data)?> ReceiveAsync(WebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[16 * 1024];
        using var ms = new MemoryStream();
        while (true)
        {
            var r = await ws.ReceiveAsync(buffer, ct);
            if (r.MessageType == WebSocketMessageType.Close) return null;
            ms.Write(buffer, 0, r.Count);
            if (ms.Length > 1_000_000) return null;
            if (r.EndOfMessage) return (r.MessageType, ms.ToArray());
        }
    }

    private static async Task SendLoopAsync(Client c, CancellationToken ct)
    {
        try
        {
            await foreach (var f in c.Out.Reader.ReadAllAsync(ct))
            {
                if (c.Ws.State != WebSocketState.Open) break;
                await c.Ws.SendAsync(f.Data, f.Type, true, ct);
            }
            if (c.Ws.State == WebSocketState.Open)
                await c.Ws.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None);
        }
        catch { }
    }

    private static void Enqueue(Client c, JsonNode json) =>
        c.Out.Writer.TryWrite(new Frame(WebSocketMessageType.Text, Encoding.UTF8.GetBytes(json.ToJsonString())));

    // ------------------------------------------------------------ message handling

    private void HandleText(Client c, byte[] data)
    {
        JsonObject? root;
        try { root = JsonNode.Parse(data) as JsonObject; } catch { return; }
        if (root is null) return;

        switch (root["op"]?.GetValue<string>())
        {
            case "ping":
                Enqueue(c, new JsonObject { ["op"] = "pong" });
                break;

            case "relay":
            {
                var to = root["to"]?.GetValue<string>();
                if (root["msg"] is not JsonObject msg || string.IsNullOrEmpty(to)) return;
                root.Remove("msg");

                // The server stamps the sender identity — clients cannot impersonate others.
                msg["app"] = "NQPTT";
                msg["from"] = "srv:" + c.Code;
                msg["code"] = c.Code;
                msg["name"] = c.Name;
                msg["dept"] = c.Dept;
                msg["dev"] = c.DeviceName;

                var envelope = new JsonObject { ["op"] = "msg", ["fromNo"] = c.No, ["msg"] = msg };
                var bytes = Encoding.UTF8.GetBytes(envelope.ToJsonString());
                foreach (var t in _clients.Values)
                {
                    if (t.No != c.No && string.Equals(t.Code, to, StringComparison.OrdinalIgnoreCase))
                        t.Out.Writer.TryWrite(new Frame(WebSocketMessageType.Text, bytes));
                }

                var type = msg["t"]?.GetValue<string>() ?? "";
                if (_o.LogEvents && LoggedTypes.Contains(type))
                {
                    var cid = msg["cid"]?.GetValue<string>();
                    // Clients resend signals for reliability (INVITE every second) — log each one once.
                    var key = $"{type}|{cid}|{c.Code}|{to}";
                    if (cid is null || _logged.TryAdd(key, DateTime.UtcNow))
                        _events.Writer.TryWrite(new EventRow(DateTime.UtcNow, type, c.Code, to, cid));
                    if (_logged.Count > 5000)
                    {
                        var cutoff = DateTime.UtcNow.AddMinutes(-10);
                        foreach (var kv in _logged) if (kv.Value < cutoff) _logged.TryRemove(kv.Key, out _);
                    }
                }
                break;
            }
        }
    }

    /// Binary frame: 'A' | n (1 byte) | n × target client number (int32 BE) | audio packet.
    private void HandleBinary(Client c, byte[] data)
    {
        if (data.Length < 3 || data[0] != 0x41) return;
        int n = data[1];
        int header = 2 + 4 * n;
        if (n == 0 || data.Length <= header) return;
        var inner = data.AsSpan(header).ToArray();
        for (int i = 0; i < n; i++)
        {
            int no = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(2 + 4 * i, 4));
            if (no != c.No && _clients.TryGetValue(no, out var target))
                target.Out.Writer.TryWrite(new Frame(WebSocketMessageType.Binary, inner));
        }
    }

    private void BroadcastPresence()
    {
        var online = _clients.Values
            .GroupBy(x => x.Code, StringComparer.OrdinalIgnoreCase)
            .ToDictionary(g => g.Key, g => g.OrderByDescending(x => x.No).First(), StringComparer.OrdinalIgnoreCase);

        var peers = new JsonArray();
        foreach (var e in _dir)
        {
            online.TryGetValue(e.Code, out var cl);
            peers.Add(new JsonObject
            {
                ["code"] = e.Code,
                ["name"] = e.Name,
                ["dept"] = e.Department,
                ["online"] = cl is not null,
                ["no"] = cl?.No ?? 0,
                ["device"] = cl?.DeviceName ?? ""
            });
        }
        var bytes = Encoding.UTF8.GetBytes(new JsonObject { ["op"] = "presence", ["peers"] = peers }.ToJsonString());
        foreach (var c in _clients.Values)
            c.Out.Writer.TryWrite(new Frame(WebSocketMessageType.Text, bytes));
    }
}
