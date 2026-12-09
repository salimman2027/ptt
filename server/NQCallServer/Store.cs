using System.Security.Cryptography;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.Options;

namespace NQCallServer;

public record Employee(string Code, string Name, string Department, bool IsActive, bool HasPin);

public record EventRow(DateTime At, string Type, string FromCode, string ToCode, string? CallId);

public class CallOptions
{
    /// SQLite file holding employees, PINs and the event log. Relative paths are under the app folder.
    public string DatabasePath { get; set; } = "App_Data/nqcall.db";
    public string AdminKey { get; set; } = "";
    public bool LogEvents { get; set; } = true;
}

/// Standalone storage — no dependency on NQ ERP or SQL Server.
public class Store
{
    private readonly string _cs;

    public Store(IOptions<CallOptions> o, IWebHostEnvironment env)
    {
        var path = o.Value.DatabasePath;
        if (!Path.IsPathRooted(path)) path = Path.Combine(env.ContentRootPath, path);
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        _cs = new SqliteConnectionStringBuilder { DataSource = path, Cache = SqliteCacheMode.Shared }.ToString();
        Init();
    }

    private SqliteConnection Open()
    {
        var c = new SqliteConnection(_cs);
        c.Open();
        return c;
    }

    private void Init()
    {
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = @"
PRAGMA journal_mode=WAL;
CREATE TABLE IF NOT EXISTS Employees(
    Code       TEXT NOT NULL PRIMARY KEY COLLATE NOCASE,
    Name       TEXT NOT NULL,
    Department TEXT NOT NULL DEFAULT '',
    PinHash    BLOB NULL,
    Salt       BLOB NULL,
    IsActive   INTEGER NOT NULL DEFAULT 1,
    CreatedAt  TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS Events(
    Id        INTEGER PRIMARY KEY AUTOINCREMENT,
    At        TEXT NOT NULL,
    EventType TEXT NOT NULL,
    FromCode  TEXT NOT NULL,
    ToCode    TEXT NOT NULL,
    CallId    TEXT NULL);
CREATE INDEX IF NOT EXISTS IX_Events_At ON Events(At);";
        cmd.ExecuteNonQuery();
    }

    // ------------------------------------------------------------ employees

    public List<Employee> LoadEmployees()
    {
        var list = new List<Employee>();
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "SELECT Code, Name, Department, IsActive, PinHash IS NOT NULL FROM Employees ORDER BY Name";
        using var r = cmd.ExecuteReader();
        while (r.Read())
            list.Add(new Employee(r.GetString(0), r.GetString(1), r.GetString(2), r.GetInt64(3) == 1, r.GetInt64(4) == 1));
        return list;
    }

    /// Insert or update an employee. A null/empty pin keeps the current PIN.
    public void UpsertEmployee(string code, string name, string dept, bool active, string? pin)
    {
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = @"
INSERT INTO Employees(Code, Name, Department, IsActive, CreatedAt) VALUES($c, $n, $d, $a, $t)
ON CONFLICT(Code) DO UPDATE SET Name = $n, Department = $d, IsActive = $a;";
        cmd.Parameters.AddWithValue("$c", code);
        cmd.Parameters.AddWithValue("$n", name);
        cmd.Parameters.AddWithValue("$d", dept);
        cmd.Parameters.AddWithValue("$a", active ? 1 : 0);
        cmd.Parameters.AddWithValue("$t", DateTime.UtcNow.ToString("O"));
        cmd.ExecuteNonQuery();
        if (!string.IsNullOrEmpty(pin)) SetPin(code, pin);
    }

    public void SetPin(string code, string pin)
    {
        var salt = RandomNumberGenerator.GetBytes(16);
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "UPDATE Employees SET PinHash = $h, Salt = $s WHERE Code = $c";
        cmd.Parameters.AddWithValue("$h", Hash(pin, salt));
        cmd.Parameters.AddWithValue("$s", salt);
        cmd.Parameters.AddWithValue("$c", code);
        cmd.ExecuteNonQuery();
    }

    public void DeleteEmployee(string code)
    {
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "DELETE FROM Employees WHERE Code = $c";
        cmd.Parameters.AddWithValue("$c", code);
        cmd.ExecuteNonQuery();
    }

    /// Returns the employee when code + PIN are valid and the account is active.
    public Employee? VerifyLogin(string code, string pin)
    {
        if (string.IsNullOrEmpty(code) || string.IsNullOrEmpty(pin)) return null;
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "SELECT Code, Name, Department, IsActive, PinHash, Salt FROM Employees WHERE Code = $c";
        cmd.Parameters.AddWithValue("$c", code);
        using var r = cmd.ExecuteReader();
        if (!r.Read() || r.GetInt64(3) != 1 || r.IsDBNull(4) || r.IsDBNull(5)) return null;
        var hash = (byte[])r[4];
        var salt = (byte[])r[5];
        if (!CryptographicOperations.FixedTimeEquals(hash, Hash(pin, salt))) return null;
        return new Employee(r.GetString(0), r.GetString(1), r.GetString(2), true, true);
    }

    private static byte[] Hash(string pin, byte[] salt) =>
        Rfc2898DeriveBytes.Pbkdf2(pin, salt, 100_000, HashAlgorithmName.SHA256, 32);

    // ------------------------------------------------------------ events

    public void LogEvent(EventRow e)
    {
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "INSERT INTO Events(At, EventType, FromCode, ToCode, CallId) VALUES($a, $t, $f, $to, $cid)";
        cmd.Parameters.AddWithValue("$a", e.At.ToString("O"));
        cmd.Parameters.AddWithValue("$t", e.Type);
        cmd.Parameters.AddWithValue("$f", e.FromCode);
        cmd.Parameters.AddWithValue("$to", e.ToCode);
        cmd.Parameters.AddWithValue("$cid", (object?)e.CallId ?? DBNull.Value);
        cmd.ExecuteNonQuery();
    }

    public List<object> GetEvents(int top)
    {
        var list = new List<object>();
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "SELECT Id, At, EventType, FromCode, ToCode, CallId FROM Events ORDER BY Id DESC LIMIT $n";
        cmd.Parameters.AddWithValue("$n", top);
        using var r = cmd.ExecuteReader();
        while (r.Read())
        {
            list.Add(new
            {
                id = r.GetInt64(0),
                at = r.GetString(1),
                type = r.GetString(2),
                from = r.GetString(3),
                to = r.GetString(4),
                callId = r.IsDBNull(5) ? null : r.GetString(5)
            });
        }
        return list;
    }

    /// Keeps the log from growing forever.
    public void PurgeEvents(int keepDays)
    {
        using var c = Open();
        using var cmd = c.CreateCommand();
        cmd.CommandText = "DELETE FROM Events WHERE At < $cut";
        cmd.Parameters.AddWithValue("$cut", DateTime.UtcNow.AddDays(-keepDays).ToString("O"));
        cmd.ExecuteNonQuery();
    }
}
