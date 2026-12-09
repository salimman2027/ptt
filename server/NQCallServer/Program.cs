using System.Security.Cryptography;
using System.Text;
using Microsoft.Extensions.Options;
using NQCallServer;

var builder = WebApplication.CreateBuilder(args);

builder.Services.Configure<CallOptions>(builder.Configuration.GetSection("CallServer"));
builder.Services.AddSingleton<Store>();
builder.Services.AddSingleton<CallHub>();
builder.Services.AddHostedService(sp => sp.GetRequiredService<CallHub>());

var app = builder.Build();

app.UseDefaultFiles();
app.UseStaticFiles();
app.UseWebSockets(new WebSocketOptions { KeepAliveInterval = TimeSpan.FromSeconds(20) });

// ---------------------------------------------------------------- real-time endpoint (used by the Android app)
app.Map("/ws", async (HttpContext ctx, CallHub hub) =>
{
    if (!ctx.WebSockets.IsWebSocketRequest)
    {
        ctx.Response.StatusCode = StatusCodes.Status400BadRequest;
        await ctx.Response.WriteAsync("WebSocket endpoint");
        return;
    }
    using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
    await hub.RunClientAsync(ws, ctx.RequestAborted);
});

app.MapGet("/api/health", (CallHub hub) =>
    Results.Ok(new { ok = true, online = hub.OnlineCount, employees = hub.Directory.Count }));

// ---------------------------------------------------------------- admin API (protected by X-Admin-Key)
var admin = app.MapGroup("/api/admin").AddEndpointFilter(async (ctx, next) =>
{
    var o = ctx.HttpContext.RequestServices.GetRequiredService<IOptions<CallOptions>>().Value;
    var key = ctx.HttpContext.Request.Headers["X-Admin-Key"].ToString();
    if (string.IsNullOrEmpty(o.AdminKey) || o.AdminKey.StartsWith("CHANGE-ME") ||
        !CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(key), Encoding.UTF8.GetBytes(o.AdminKey)))
        return Results.Unauthorized();
    return await next(ctx);
});

admin.MapGet("/employees", (CallHub hub, Store store) =>
{
    var onl = hub.OnlineByCode();
    return Results.Ok(new
    {
        online = hub.OnlineCount,
        employees = store.LoadEmployees().Select(e => new
        {
            code = e.Code,
            name = e.Name,
            dept = e.Department,
            active = e.IsActive,
            hasPin = e.HasPin,
            online = onl.ContainsKey(e.Code),
            device = onl.GetValueOrDefault(e.Code, "")
        })
    });
});

// Add or edit one employee (pin optional on edit).
admin.MapPost("/employees", (EmployeeRequest req, Store store, CallHub hub) =>
{
    var error = Validate(req);
    if (error is not null) return Results.BadRequest(new { error });
    store.UpsertEmployee(req.Code.Trim(), req.Name.Trim(), (req.Department ?? "").Trim(), req.Active ?? true, req.Pin);
    hub.ReloadDirectory();
    return Results.Ok(new { ok = true });
});

// Bulk import: one employee per line → code,name,department,pin
admin.MapPost("/employees/import", (ImportRequest req, Store store, CallHub hub) =>
{
    int added = 0;
    var errors = new List<string>();
    var lines = (req.Csv ?? "").Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
    for (int i = 0; i < lines.Length; i++)
    {
        var parts = lines[i].Split(new[] { ',', ';', '\t' }).Select(x => x.Trim()).ToArray();
        if (parts.Length < 2) { errors.Add($"سطر {i + 1}: يجب أن يحتوي على الكود والاسم على الأقل"); continue; }
        var r = new EmployeeRequest(parts[0], parts[1], parts.ElementAtOrDefault(2), parts.ElementAtOrDefault(3), true);
        var err = Validate(r);
        if (err is not null) { errors.Add($"سطر {i + 1}: {err}"); continue; }
        store.UpsertEmployee(r.Code, r.Name, r.Department ?? "", true, string.IsNullOrEmpty(r.Pin) ? null : r.Pin);
        added++;
    }
    hub.ReloadDirectory();
    return Results.Ok(new { added, errors });
});

admin.MapDelete("/employees/{code}", (string code, Store store, CallHub hub) =>
{
    store.DeleteEmployee(code);
    hub.ReloadDirectory();
    return Results.Ok(new { ok = true });
});

admin.MapGet("/events", (int? top, Store store) =>
    Results.Ok(store.GetEvents(Math.Clamp(top ?? 200, 1, 1000))));

app.Run();

static string? Validate(EmployeeRequest r)
{
    if (string.IsNullOrWhiteSpace(r.Code)) return "الكود مطلوب";
    if (r.Code.Trim().Length > 50) return "الكود طويل جداً";
    if (string.IsNullOrWhiteSpace(r.Name)) return "الاسم مطلوب";
    if (!string.IsNullOrEmpty(r.Pin) && (r.Pin.Length < 4 || r.Pin.Length > 8 || !r.Pin.All(char.IsDigit)))
        return "رمز الدخول يجب أن يكون من 4 إلى 8 أرقام";
    return null;
}

public record EmployeeRequest(string Code, string Name, string? Department, string? Pin, bool? Active);
public record ImportRequest(string? Csv);
