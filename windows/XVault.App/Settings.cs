using System.IO;
using System.Text.Json;
using Microsoft.Win32;

namespace XVault.App;

public sealed class Settings
{
    // XVAULT_HOME (for testing) redirects settings and default folders.
    static readonly string? Sandbox = Environment.GetEnvironmentVariable("XVAULT_HOME");
    static readonly string Dir = Sandbox ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "XVault");
    static string FilePath => Path.Combine(Dir, "settings.json");
    static readonly string Home = Sandbox ?? Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);

    public string VaultPath { get; set; } = Path.Combine(Home, "XVault", "Vault");
    public string InboxPath { get; set; } = Path.Combine(Home, "XVault", "Inbox");
    public int AutoLockMinutes { get; set; } = 5;
    public bool StartWithWindows { get; set; }

    public static Settings Load()
    {
        try
        {
            if (File.Exists(FilePath))
                return JsonSerializer.Deserialize<Settings>(File.ReadAllText(FilePath)) ?? new Settings();
        }
        catch { }
        return new Settings();
    }

    public void Save()
    {
        Directory.CreateDirectory(Dir);
        File.WriteAllText(FilePath, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
        ApplyStartup();
    }

    void ApplyStartup()
    {
        if (Sandbox != null) return;
        using var run = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true);
        if (run == null) return;
        if (StartWithWindows) run.SetValue("XVault", $"\"{Environment.ProcessPath}\" --tray");
        else run.DeleteValue("XVault", false);
    }
}
