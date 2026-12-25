using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

namespace ArchiveWatcherLauncher
{
    static class Program
    {
        [STAThread]
        static void Main()
        {
#if MODE_WEB
            const string Mode = "web";
            const string ScriptName = "Windows-Web-App.ps1";
            const string ErrorLogName = "last-error-web.log";
            const string ExtraArgs = "-NoPause";
            const string AppTitle = "Archive Watcher Web";
            const bool UseSta = false;
#else
            const string Mode = "desktop";
            const string ScriptName = "Windows-APK-Manager.ps1";
            const string ErrorLogName = "last-error-desktop.log";
            const string ExtraArgs = "-NoPause";
            const string AppTitle = "Archive Watcher Desktop";
            const bool UseSta = true;
#endif
            Mutex desktopMutex = null;
            try
            {
#if !MODE_WEB
                bool createdNew;
                desktopMutex = new Mutex(true, @"Local\ArchiveWatcherDesktopLauncher", out createdNew);
                if (!createdNew)
                {
                    MessageBox.Show(
                        "Windows APK Manager is already running.",
                        AppTitle,
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Information
                    );
                    return;
                }
#endif
                string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                string runtimeDir = Path.Combine(localAppData, "ArchiveWatcher", "runtime", Mode);
                string cacheDir = Path.Combine(localAppData, "ArchiveWatcher", "cache");
                Directory.CreateDirectory(runtimeDir);
                Directory.CreateDirectory(cacheDir);

                string errorLogPath = Path.Combine(cacheDir, ErrorLogName);
                string readyFilePath = Path.Combine(cacheDir, "web-ready.txt");
#if MODE_WEB
                string existingUrl = FindRunningWebApp(readyFilePath);
                if (!string.IsNullOrEmpty(existingUrl))
                {
                    OpenBrowserApp(existingUrl);
                    return;
                }
                TryDeleteFile(readyFilePath);
#endif
                TryDeleteFile(errorLogPath);

                Assembly asm = Assembly.GetExecutingAssembly();
                string scriptPath = Path.Combine(runtimeDir, ScriptName);
                ExtractResource(asm, "ArchiveWatcher.App.ps1", scriptPath);

#if MODE_WEB
                string webDir = Path.Combine(runtimeDir, "web");
                Directory.CreateDirectory(webDir);
                ExtractResource(asm, "ArchiveWatcher.index.html", Path.Combine(webDir, "index.html"));
#endif

                string exeDir = Path.GetDirectoryName(asm.Location);
                string escapedScript = scriptPath.Replace("'", "''");
                string escapedLog = errorLogPath.Replace("'", "''");
                string psCommand =
                    "$ErrorActionPreference='Stop';" +
                    "try { & '" + escapedScript + "' " + ExtraArgs + " } " +
                    "catch { " +
                    "try { " +
                    "$msg = ($_ | Out-String).Trim(); " +
                    "if (-not $msg) { $msg = $_.Exception.Message }; " +
                    "Set-Content -Path '" + escapedLog + "' -Value $msg -Encoding UTF8 " +
                    "} catch {}; " +
                    "exit 1 }";
                string encodedCmd = Convert.ToBase64String(System.Text.Encoding.Unicode.GetBytes(psCommand));
                string psArgs = (UseSta ? "-STA " : "") +
                    "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -EncodedCommand " + encodedCmd;

                string psExe = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.System),
                    @"WindowsPowerShell\v1.0\powershell.exe"
                );
                if (!File.Exists(psExe))
                {
                    psExe = "powershell.exe";
                }

                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = psExe;
                psi.Arguments = psArgs;
                psi.WorkingDirectory = runtimeDir;
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                psi.EnvironmentVariables["ARCHIVE_WATCHER_NO_PAUSE"] = "1";
                psi.EnvironmentVariables["ARCHIVE_WATCHER_READY_FILE"] = readyFilePath;
                if (!string.IsNullOrEmpty(exeDir))
                {
                    psi.EnvironmentVariables["ARCHIVE_WATCHER_EXE_DIR"] = exeDir;
                }

                Process proc = Process.Start(psi);
                if (proc == null)
                {
                    MessageBox.Show(
                        "Failed to start PowerShell runtime.",
                        AppTitle,
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Error
                    );
                    return;
                }

#if MODE_WEB
                bool ready = false;
                for (int i = 0; i < 60; i++)
                {
                    if (File.Exists(readyFilePath))
                    {
                        ready = true;
                        break;
                    }
                    if (proc.HasExited)
                    {
                        break;
                    }
                    Thread.Sleep(250);
                }
                if (!ready)
                {
                    if (proc.HasExited)
                    {
                        ShowErrorLog(errorLogPath, AppTitle, proc.ExitCode);
                    }
                    else if (File.Exists(errorLogPath))
                    {
                        ShowErrorLog(errorLogPath, AppTitle, -1);
                    }
                    else
                    {
                        MessageBox.Show(
                            "Archive Watcher Web did not finish starting within 15 seconds.\n\nTry closing any background powershell.exe instances or run Start-Windows-Web-App.bat to see console output.",
                            AppTitle,
                            MessageBoxButtons.OK,
                            MessageBoxIcon.Error
                        );
                    }
                }
#else
                proc.WaitForExit();
                if (proc.ExitCode != 0)
                {
                    ShowErrorLog(errorLogPath, AppTitle, proc.ExitCode);
                }
#endif
            }
            catch (Exception ex)
            {
                MessageBox.Show(
                    ex.Message,
                    AppTitle,
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Error
                );
            }
            finally
            {
                if (desktopMutex != null)
                {
                    try { desktopMutex.ReleaseMutex(); } catch { }
                    try { desktopMutex.Dispose(); } catch { }
                }
            }
        }

#if MODE_WEB
        static string FindRunningWebApp(string readyFilePath)
        {
            string[] candidates = new string[2];
            int count = 0;
            try
            {
                if (File.Exists(readyFilePath))
                {
                    string cached = File.ReadAllText(readyFilePath).Trim();
                    if (cached.Length > 0)
                    {
                        candidates[count++] = cached;
                    }
                }
            }
            catch
            {
            }
            candidates[count++] = "http://127.0.0.1:47831/";

            for (int i = 0; i < count; i++)
            {
                string baseUrl = candidates[i].TrimEnd('/');
                if (IsArchiveWatcherAlive(baseUrl))
                {
                    return baseUrl + "/";
                }
            }
            return null;
        }

        static bool IsArchiveWatcherAlive(string baseUrl)
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(baseUrl + "/api/ping");
                req.Method = "GET";
                req.Timeout = 450;
                req.ReadWriteTimeout = 450;
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                {
                    if ((int)resp.StatusCode != 200) return false;
                    Stream stream = resp.GetResponseStream();
                    if (stream == null) return false;
                    using (StreamReader sr = new StreamReader(stream))
                    {
                        string body = sr.ReadToEnd();
                        return body.IndexOf("archive-watcher-web", StringComparison.OrdinalIgnoreCase) >= 0;
                    }
                }
            }
            catch
            {
                return false;
            }
        }

        static void OpenBrowserApp(string url)
        {
            string[] browsers = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), @"Microsoft\Edge\Application\msedge.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), @"Microsoft\Edge\Application\msedge.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), @"Google\Chrome\Application\chrome.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), @"Google\Chrome\Application\chrome.exe")
            };
            try
            {
                for (int i = 0; i < browsers.Length; i++)
                {
                    if (!string.IsNullOrEmpty(browsers[i]) && File.Exists(browsers[i]))
                    {
                        ProcessStartInfo psi = new ProcessStartInfo();
                        psi.FileName = browsers[i];
                        psi.Arguments = "--app=" + url;
                        psi.UseShellExecute = true;
                        Process.Start(psi);
                        return;
                    }
                }
            }
            catch
            {
            }
            try
            {
                ProcessStartInfo fallback = new ProcessStartInfo();
                fallback.FileName = url;
                fallback.UseShellExecute = true;
                Process.Start(fallback);
            }
            catch
            {
            }
        }
#endif

        static void TryDeleteFile(string path)
        {
            try
            {
                if (File.Exists(path))
                {
                    File.Delete(path);
                }
            }
            catch
            {
            }
        }

        static bool FilesEqual(byte[] expected, string path)
        {
            try
            {
                if (!File.Exists(path)) return false;
                byte[] existing = File.ReadAllBytes(path);
                if (existing.Length != expected.Length) return false;
                for (int i = 0; i < expected.Length; i++)
                {
                    if (existing[i] != expected[i]) return false;
                }
                return true;
            }
            catch
            {
                return false;
            }
        }

        static void ExtractResource(Assembly asm, string resourceName, string targetPath)
        {
            using (Stream stream = asm.GetManifestResourceStream(resourceName))
            {
                if (stream == null)
                {
                    throw new InvalidOperationException("Missing embedded resource: " + resourceName);
                }
                byte[] data;
                using (MemoryStream ms = new MemoryStream())
                {
                    stream.CopyTo(ms);
                    data = ms.ToArray();
                }
                if (FilesEqual(data, targetPath))
                {
                    return;
                }
                string tmpPath = targetPath + ".tmp";
                File.WriteAllBytes(tmpPath, data);
                for (int attempt = 0; attempt < 5; attempt++)
                {
                    try
                    {
                        if (File.Exists(targetPath))
                        {
                            File.Delete(targetPath);
                        }
                        File.Move(tmpPath, targetPath);
                        return;
                    }
                    catch
                    {
                        if (attempt == 4) throw;
                        Thread.Sleep(150);
                    }
                }
            }
        }

        static void ShowErrorLog(string errorLogPath, string appTitle, int exitCode)
        {
            string details = "Exited with code " + exitCode + ".";
            try
            {
                if (File.Exists(errorLogPath))
                {
                    string text = File.ReadAllText(errorLogPath).Trim();
                    if (text.Length > 0)
                    {
                        details = text;
                    }
                }
            }
            catch
            {
            }
            MessageBox.Show(details, appTitle, MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }
}
