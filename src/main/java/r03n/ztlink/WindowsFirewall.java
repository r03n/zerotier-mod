package r03n.ztlink;

import com.mojang.logging.LogUtils;
import com.sun.jna.Native;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Ole32;
import com.sun.jna.platform.win32.Shell32;
import com.sun.jna.platform.win32.ShellAPI;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinReg;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.ptr.IntByReference;
import org.slf4j.Logger;
import r03n.ztlink.zt.Platform;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * The Windows Firewall rule that lets ZeroTier's inbound UDP reach this game's Java program.
 *
 * <p>Windows asks about a program only once: if that prompt was dismissed it leaves block rules
 * behind and never asks again, and a block rule wins over any allow rule. So the rule is changed
 * explicitly, by an elevated PowerShell that Windows confirms with a UAC prompt.
 * Reading the current state needs no elevation.
 */
public final class WindowsFirewall {
    private static final Logger LOG = LogUtils.getLogger();
    private static final String RULES_KEY =
            "SYSTEM\\CurrentControlSet\\Services\\SharedAccess\\Parameters\\FirewallPolicy\\FirewallRules";
    private static final int SEE_MASK_NOASYNC = 0x100;

    public enum Status {
        /** Not Windows, or the running Java program is unknown. */
        UNSUPPORTED,
        /** The firewall rules could not be read. */
        UNKNOWN,
        /** ZTLink's rule does not exist. */
        OFF,
        /** ZTLink's rule exists and nothing blocks the program. */
        ON,
        /** A rule blocks inbound UDP to the program. */
        BLOCKED
    }

    public enum Outcome { DONE, DECLINED, FAILED }

    /** The change in progress; one at a time, even if the screen is closed and reopened meanwhile. */
    private static CompletableFuture<Outcome> pending;

    private WindowsFirewall() {}

    /** Full path of the running Java program (normally javaw.exe), or null if unsupported. */
    public static String program() {
        return Platform.isWindows() ? ProcessHandle.current().info().command().orElse(null) : null;
    }

    public static Status status() {
        String program = program();
        if (program == null) return Status.UNSUPPORTED;
        try {
            Map<String, String> rules = new HashMap<>();
            Advapi32Util.registryGetValues(WinReg.HKEY_LOCAL_MACHINE, RULES_KEY)
                    .forEach((name, rule) -> rules.put(name, String.valueOf(rule)));
            return statusOf(rules, program);
        } catch (Throwable t) { // Win32Exception, or a linkage error if JNA is unusable
            LOG.warn("ZTLink: could not read the Windows Firewall rules", t);
            return Status.UNKNOWN;
        }
    }

    /** @param rules rule name to definition, e.g. {@code v2.30|Action=Allow|Active=TRUE|Dir=In|Protocol=17|App=C:\...|} */
    static Status statusOf(Map<String, String> rules, String program) {
        if (rules.values().stream().anyMatch(r -> isActiveUdpRule(r, "Block", program))) return Status.BLOCKED;
        String own = rules.get(ruleName(program));
        return own != null && isActiveUdpRule(own, "Allow", program) ? Status.ON : Status.OFF;
    }

    private static boolean isActiveUdpRule(String rule, String action, String program) {
        Map<String, String> fields = new HashMap<>();
        for (String part : rule.split("\\|")) {
            int eq = part.indexOf('=');
            if (eq > 0) fields.put(part.substring(0, eq), part.substring(eq + 1));
        }
        String protocol = fields.get("Protocol"); // absent = any
        return action.equalsIgnoreCase(fields.get("Action"))
                && "TRUE".equalsIgnoreCase(fields.get("Active"))
                && "In".equalsIgnoreCase(fields.get("Dir"))
                && (protocol == null || protocol.equals("17"))
                && program.equalsIgnoreCase(fields.get("App"));
    }

    /** One rule per Java program, since launchers and instances can each bring their own. */
    static String ruleName(String program) {
        return "ZTLink-UDP-In-" + Integer.toHexString(program.toLowerCase(Locale.ROOT).hashCode());
    }

    /** The change in progress, or null. Main thread only. */
    public static CompletableFuture<Outcome> pending() {
        return pending != null && !pending.isDone() ? pending : null;
    }

    /**
     * Ask Windows (UAC prompt) to add or remove the rule. Main thread only; does nothing new while
     * an earlier request is still open.
     */
    public static CompletableFuture<Outcome> request(boolean allow) {
        if (pending() != null) return pending;
        String program = program();
        if (program == null) return CompletableFuture.completedFuture(Outcome.FAILED);

        CompletableFuture<Outcome> result = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            Outcome outcome = Outcome.FAILED;
            try {
                outcome = runElevated(script(program, allow));
                LOG.info("ZTLink: {} the Windows Firewall rule for {}: {}", allow ? "add" : "remove", program, outcome);
            } catch (Throwable e) {
                LOG.warn("ZTLink: could not change the Windows Firewall rule", e);
            } finally {
                result.complete(outcome);
            }
        }, "ztlink-firewall");
        t.setDaemon(true);
        pending = result;
        t.start();
        return result;
    }

    /** Must not contain double quotes: it is passed as one double-quoted argument. */
    static String script(String program, boolean allow) {
        String name = quote(ruleName(program));
        String body = "Remove-NetFirewallRule -Name " + name + " -ErrorAction SilentlyContinue; ";
        if (allow) {
            body += "$p = " + quote(program) + "; "
                    // Left behind when Windows' own prompt was dismissed; they would override the allow rule.
                    + "Get-NetFirewallRule -Direction Inbound -Action Block -ErrorAction SilentlyContinue"
                    + " | Where-Object { ($_ | Get-NetFirewallApplicationFilter).Program -eq $p"
                    + " -and ($_ | Get-NetFirewallPortFilter).Protocol -in 'UDP', 'Any' }"
                    + " | Remove-NetFirewallRule; "
                    + "New-NetFirewallRule -Name " + name + " -DisplayName 'ZTLink (Minecraft)'"
                    + " -Description 'Lets ZeroTier connect directly to Minecraft. Added from the ZTLink mod settings.'"
                    + " -Direction Inbound -Action Allow -Protocol UDP -Profile Any -Program $p | Out-Null; ";
        }
        return "$ErrorActionPreference = 'Stop'; try { " + body + "exit 0 } catch { exit 1 }";
    }

    /** PowerShell single-quoted literal. PowerShell also accepts typographic quotes as delimiters. */
    private static String quote(String s) {
        return "'" + s.replaceAll("['\u2018\u2019\u201a\u201b]", "$0$0") + "'";
    }

    private static Outcome runElevated(String script) {
        String systemRoot = System.getenv("SystemRoot");
        Path powershell = Path.of(systemRoot == null ? "C:\\Windows" : systemRoot,
                "System32", "WindowsPowerShell", "v1.0", "powershell.exe");

        ShellAPI.SHELLEXECUTEINFO info = new ShellAPI.SHELLEXECUTEINFO();
        info.cbSize = info.size();
        info.fMask = Shell32.SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC;
        // Without a window the UAC prompt may only blink in the taskbar.
        info.hwnd = User32.INSTANCE.GetForegroundWindow();
        info.lpVerb = "runas";
        info.lpFile = powershell.toString();
        info.lpParameters = "-NoProfile -NonInteractive -Command \"" + script + "\"";
        info.nShow = WinUser.SW_HIDE;

        boolean com = Ole32.INSTANCE.CoInitializeEx(null,
                Ole32.COINIT_APARTMENTTHREADED | Ole32.COINIT_DISABLE_OLE1DDE).intValue() >= 0;
        try {
            if (!Shell32.INSTANCE.ShellExecuteEx(info)) {
                int error = Native.getLastError();
                if (error == WinError.ERROR_CANCELLED) return Outcome.DECLINED;
                LOG.warn("ZTLink: could not start the elevated firewall command, Windows error {}", error);
                return Outcome.FAILED;
            }
            try {
                Kernel32.INSTANCE.WaitForSingleObject(info.hProcess, WinBase.INFINITE);
                IntByReference exit = new IntByReference(-1);
                Kernel32.INSTANCE.GetExitCodeProcess(info.hProcess, exit);
                if (exit.getValue() == 0) return Outcome.DONE;
                LOG.warn("ZTLink: the elevated firewall command failed, exit code {}", exit.getValue());
                return Outcome.FAILED;
            } finally {
                Kernel32.INSTANCE.CloseHandle(info.hProcess);
            }
        } finally {
            if (com) Ole32.INSTANCE.CoUninitialize();
        }
    }
}
