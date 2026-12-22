using System;
using System.Diagnostics;
using System.IO;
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
            try
            {
                string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                string runtimeDir = Path.Combine(localAppData, "ArchiveWatcher", "runtime", Mode);
                string cacheDir = Path.Combine(localAppData, "ArchiveWatcher", "cache");
                Directory.CreateDirectory(runtimeDir);
                Directory.CreateDirectory(cacheDir);

                string errorLogPath = Path.Combine(cacheDir, ErrorLogName);
                try
                {
                    if (File.Exists(errorLogPath))
                    {
                        File.Delete(errorLogPath);
                    }
                }
                catch
                {
                }

                Assembly asm = Assembly.GetExecutingAssembly();
                string scriptPath = Path.Combine(runtimeDir, ScriptName);
                ExtractResource(asm, "ArchiveWatcher.App.ps1", scriptPath);

#if MODE_WEB
                string webDir = Path.Combine(runtimeDir, "web");
                Directory.CreateDirectory(webDir);
                ExtractResource(asm, "ArchiveWatcher.index.html", Path.Combine(webDir, "index.html"));
#endif

                string exeDir = Path.GetDirectoryName(asm.Location);
                string psArgs = (UseSta ? "-STA " : "") +
                    "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"" +
                    scriptPath + "\" " + ExtraArgs;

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
                if (proc.WaitForExit(2000) && proc.ExitCode != 0)
                {
                    ShowErrorLog(errorLogPath, AppTitle, proc.ExitCode);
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
        }

        static void ExtractResource(Assembly asm, string resourceName, string targetPath)
        {
            using (Stream stream = asm.GetManifestResourceStream(resourceName))
            {
                if (stream == null)
                {
                    throw new InvalidOperationException("Missing embedded resource: " + resourceName);
                }
                string tmpPath = targetPath + ".tmp";
                using (FileStream fs = new FileStream(tmpPath, FileMode.Create, FileAccess.Write, FileShare.None))
                {
                    stream.CopyTo(fs);
                }
                if (File.Exists(targetPath))
                {
                    try
                    {
                        File.Delete(targetPath);
                    }
                    catch
                    {
                        Thread.Sleep(150);
                        File.Delete(targetPath);
                    }
                }
                File.Move(tmpPath, targetPath);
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
