package vn.soramc.soracheck.commands;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import vn.soramc.soracheck.SoraCheckPlugin;
import vn.soramc.soracheck.modules.WatchlistManager;
import vn.soramc.soracheck.util.AlertManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class SoraCheckCommand implements CommandExecutor, TabCompleter {

    private final SoraCheckPlugin plugin;

    public SoraCheckCommand(SoraCheckPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        AlertManager alerts = plugin.getAlertManager();

        if (!sender.hasPermission("soracheck.admin") && !sender.hasPermission("soracheck.alerts")) {
            sender.sendMessage(alerts.getPrefix() + alerts.color("&cBan khong co quyen su dung lenh nay."));
            return true;
        }

        if (args.length == 0) {
            sendHelp(sender, alerts);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                if (!sender.hasPermission("soracheck.admin")) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cBan can quyen soracheck.admin."));
                    return true;
                }
                plugin.reloadPluginConfig();
                sender.sendMessage(alerts.getPrefix() + alerts.color("&aDa tai lai cau hinh SoraCheck V7 thanh cong!"));
            }
            case "debug" -> {
                if (!sender.hasPermission("soracheck.admin")) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cBan can quyen soracheck.admin."));
                    return true;
                }
                boolean next = !plugin.isDebugEnabled();
                if (args.length >= 2) {
                    if (args[1].equalsIgnoreCase("on") || args[1].equalsIgnoreCase("true")) next = true;
                    else if (args[1].equalsIgnoreCase("off") || args[1].equalsIgnoreCase("false")) next = false;
                }
                plugin.setDebugEnabled(next);
                sender.sendMessage(alerts.getPrefix() + alerts.color(next
                        ? "&aDa BAT che do DEBUG &7(in log chan doan SignProbe, Brand & Watchlist ra console)."
                        : "&eDa TAT che do DEBUG."));
            }
            case "resetbreaker" -> {
                if (!sender.hasPermission("soracheck.admin")) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cBan can quyen soracheck.admin."));
                    return true;
                }
                plugin.getBrandChannelMonitor().resetCircuitBreaker();
                sender.sendMessage(alerts.getPrefix() + alerts.color("&aDa dat lai CircuitBreaker cua Anti-FakeBedrock!"));
            }
            case "alerts" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cLenh nay chi danh cho nguoi choi."));
                    return true;
                }
                boolean enabled = alerts.toggleAlerts(p.getUniqueId());
                p.sendMessage(alerts.getPrefix() + alerts.color(enabled
                        ? "&aDa BAT canh bao SoraCheck."
                        : "&eDa TAT canh bao SoraCheck."));
            }
            case "check" -> {
                if (!sender.hasPermission("soracheck.admin")) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cBan can quyen soracheck.admin."));
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&eDung: /sc check <player> [--force]"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null || !target.isOnline()) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cKhong tim thay nguoi choi: " + args[1]));
                    return true;
                }
                if (plugin.getBedrockDetector().isBedrock(target)) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color(
                            "&e" + target.getName() + " la nguoi choi "
                                    + plugin.getBedrockDetector().getBedrockDeviceInfo(target.getUniqueId())
                                    + " &7(khong su dung Java mod)."));
                    return true;
                }
                boolean force = args.length >= 3 && (args[2].equalsIgnoreCase("--force") || args[2].equalsIgnoreCase("force"));
                if (target.hasPermission("soracheck.bypass") && !force) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color(
                            "&eLuu y: &f" + target.getName() + " &edang co quyen &fsoracheck.bypass &7(chi canh bao, KHONG kick/strike). "
                                    + "Them &f--force &7neu muon test ca hinh phat."));
                }
                sender.sendMessage(alerts.getPrefix() + alerts.color("&bDang quet mod cam cho &f" + target.getName()
                        + (force ? " &c[FORCE]" : "") + "&b..."));
                plugin.getSignModProbe().probePlayer(target, true, sender, force);
            }
            case "info" -> {
                if (args.length < 2) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&eDung: /sc info <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null || !target.isOnline()) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cKhong tim thay nguoi choi: " + args[1]));
                    return true;
                }
                UUID uuid = target.getUniqueId();
                String platform = plugin.getBedrockDetector().getBedrockDeviceInfo(uuid);
                String brand = plugin.getBrandChannelMonitor().getBrand(uuid);
                Set<String> channels = plugin.getBrandChannelMonitor().getChannels(uuid);
                int strikes = plugin.getStrikeManager().getStrikeCount(uuid);
                int maxKicks = plugin.getStrikeManager().getMaxKicksBeforeBan();
                int totalBans = plugin.getStrikeManager().getTotalBans(uuid);
                boolean watched = plugin.getWatchlistManager().isWatchlisted(uuid);
                boolean hasBypass = target.hasPermission("soracheck.bypass");
                boolean isAuth = plugin.isPlayerAuthenticated(target);
                ClientVersion cver = PacketEvents.getAPI().getPlayerManager().getClientVersion(target);
                String mining = plugin.getForensicAuditor().getMiningSummary(uuid);

                sender.sendMessage(alerts.getPrefix() + alerts.color("&bThong tin cua &f" + target.getName() + "&b:"));
                sender.sendMessage(alerts.color(" &7- Nen tang: &f" + platform
                        + " &7| Ver: &f" + (cver != null ? cver.name() : "UNKNOWN")
                        + " &7| Ping: &f" + target.getPing() + "ms"));
                sender.sendMessage(alerts.color(" &7- Bypass: " + (hasBypass ? "&cYES (bo qua tu dong!)" : "&aNO")
                        + " &7| nLoginAuth: " + (isAuth ? "&aYES" : "&eNO")
                        + " &7| Watchlist: " + (watched ? "&cYES" : "&aNO")));
                sender.sendMessage(alerts.color(" &7- Strikes: &e" + strikes + "/" + maxKicks
                        + " &7| Ban: &c" + totalBans
                        + " &7(Mod gan nhat: &f" + plugin.getStrikeManager().getLastMod(uuid) + "&7)"));
                sender.sendMessage(alerts.color(" &7- Client Brand: &e" + brand + " &7| Mining: &f" + mining));
                sender.sendMessage(alerts.color(" &7- Channels (" + channels.size() + "): &f"
                        + (channels.isEmpty() ? "(khong co)" : String.join(", ", channels))));
            }
            case "watchlist" -> {
                Map<UUID, WatchlistManager.WatchEntry> snap = plugin.getWatchlistManager().getActiveWatchlistSnapshot();
                if (snap.isEmpty()) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&aHien khong co tai khoan nao trong Watchlist 24/7."));
                    return true;
                }
                sender.sendMessage(alerts.getPrefix() + alerts.color("&bWatchlist 24/7 (&e" + snap.size() + "&b):"));
                for (var e : snap.entrySet()) {
                    WatchlistManager.WatchEntry we = e.getValue();
                    sender.sendMessage(alerts.color(" &7- &e" + we.getPlayerName()
                            + " &7(Online: " + (Bukkit.getPlayer(e.getKey()) != null ? "&aYES" : "&8NO") + "&7)"));
                }
            }
            case "audit" -> {
                if (args.length < 2) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&eDung: /sc audit <player>"));
                    return true;
                }
                UUID uuid = resolveUuid(args[1]);
                if (uuid == null) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cKhong tim thay nguoi choi: " + args[1]));
                    return true;
                }
                List<String> logs = plugin.getForensicAuditor().getRecentAuditEntries(uuid, 10);
                String mining = plugin.getForensicAuditor().getMiningSummary(uuid);
                sender.sendMessage(alerts.getPrefix() + alerts.color("&bForensic Audit &f" + args[1] + " &7(Mining: &f" + mining + "&7):"));
                if (logs.isEmpty()) {
                    sender.sendMessage(alerts.color(" &7(Chua co log drop/chest/trade nao cho tai khoan nay)"));
                    return true;
                }
                for (String line : logs) {
                    sender.sendMessage(alerts.color(" &8- &f" + line));
                }
            }
            case "strikes" -> {
                if (args.length < 2) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&eDung: /sc strikes <player>"));
                    return true;
                }
                UUID uuid = resolveUuid(args[1]);
                if (uuid == null) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cKhong tim thay du lieu nguoi choi: " + args[1]));
                    return true;
                }
                int count = plugin.getStrikeManager().getStrikeCount(uuid);
                int maxKicks = plugin.getStrikeManager().getMaxKicksBeforeBan();
                long banHours = plugin.getStrikeManager().getBanDurationHours();
                int totalBans = plugin.getStrikeManager().getTotalBans(uuid);
                String lastMod = plugin.getStrikeManager().getLastMod(uuid);
                sender.sendMessage(alerts.getPrefix() + alerts.color(
                        "&f" + args[1] + " &7hien co &e" + count + "/" + maxKicks
                                + " &7lan nhac nho (lan " + (maxKicks + 1) + " ban " + banHours + "h; da bi ban: &c"
                                + totalBans + "&7). Mod gan nhat: &c" + lastMod));
            }
            case "reset" -> {
                if (!sender.hasPermission("soracheck.admin")) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cBan can quyen soracheck.admin."));
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&eDung: /sc reset <player>"));
                    return true;
                }
                UUID uuid = resolveUuid(args[1]);
                if (uuid == null) {
                    sender.sendMessage(alerts.getPrefix() + alerts.color("&cKhong tim thay nguoi choi: " + args[1]));
                    return true;
                }
                boolean cleared = plugin.getStrikeManager().resetStrikes(uuid);
                sender.sendMessage(alerts.getPrefix() + alerts.color(cleared
                        ? "&aDa xoa toan bo strike cua &f" + args[1] + "&a."
                        : "&e" + args[1] + " &7hien khong co strike nao."));
            }
            case "status" -> {
                var cfg = plugin.getConfig();
                String mspt = String.format(Locale.US, "%.1fms", plugin.getWatchlistManager().getRecentAvgMspt());
                boolean cbOpen = plugin.getBrandChannelMonitor().isFakeBedrockCircuitOpen();
                sender.sendMessage(alerts.getPrefix() + alerts.color("&bSoraCheck v" + plugin.getDescription().getVersion() + " &7(V7 Paper/Leaf 26.2)"));
                sender.sendMessage(alerts.color(" &7- MC: &f" + Bukkit.getMinecraftVersion()
                        + " &7| PE: &e" + PacketEvents.getAPI().getVersion()
                        + " &7| ServerVer: &f" + PacketEvents.getAPI().getServerManager().getVersion().name()));
                sender.sendMessage(alerts.color(" &7- SignProbe: " + st(cfg.getBoolean("mod-probe.enabled"))
                        + " &7| Brand: " + st(cfg.getBoolean("brand-monitor.enabled"))
                        + " &7| Watchlist: " + st(cfg.getBoolean("watchlist.enabled"))
                        + " &7| Combat: " + st(cfg.getBoolean("combat-monitor.enabled"))
                        + " &7| Debug: " + st(plugin.isDebugEnabled())));
                sender.sendMessage(alerts.color(" &7- Floodgate: " + (plugin.getBedrockDetector().isFloodgateAvailable() ? "&aStrictAPI" : "&eUUID")
                        + " &7| nLogin: &f" + plugin.getNLoginStatusSummary()
                        + " &7| Breaker: " + (cbOpen ? "&cDEGRADED" : "&aARMED")
                        + " &7| Vulcan: " + (plugin.getWatchlistManager().isVulcanHooked() ? "&aON" : "&7OFF")
                        + " &7| MSPT: &e" + mspt));
            }
            default -> sendHelp(sender, alerts);
        }
        return true;
    }

    private UUID resolveUuid(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online.getUniqueId();
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) return cached.getUniqueId();
        return plugin.getStrikeManager().findUuidByName(name);
    }

    private String st(boolean on) {
        return on ? "&aON" : "&cOFF";
    }

    private void sendHelp(CommandSender sender, AlertManager alerts) {
        sender.sendMessage(alerts.getPrefix() + alerts.color("&bLenh SoraCheck V7 (Paper/Leaf 26.2):"));
        if (sender.hasPermission("soracheck.admin")) {
            sender.sendMessage(alerts.color(" &e/sc check <player> [--force] &7- Quet mod cam thu cong (dung --force khi test OP)"));
            sender.sendMessage(alerts.color(" &e/sc debug [on|off] &7- Bat/tat log chan doan ra console"));
            sender.sendMessage(alerts.color(" &e/sc reset <player> &7- Xoa lich su strike"));
            sender.sendMessage(alerts.color(" &e/sc resetbreaker &7- Dat lai CircuitBreaker Anti-FakeBedrock"));
            sender.sendMessage(alerts.color(" &e/sc reload &7- Tai lai config.yml"));
        }
        sender.sendMessage(alerts.color(" &e/sc info <player> &7- Xem brand, channels, bypass, nLogin, watchlist, strikes"));
        sender.sendMessage(alerts.color(" &e/sc watchlist &7- Xem danh sach Watchlist 24/7"));
        sender.sendMessage(alerts.color(" &e/sc audit <player> &7- Xem log forensic drop/chest/trade"));
        sender.sendMessage(alerts.color(" &e/sc strikes <player> &7- Xem so lan nhac nho"));
        sender.sendMessage(alerts.color(" &e/sc alerts &7- Bat/tat canh bao staff"));
        sender.sendMessage(alerts.color(" &e/sc status &7- Trang thai 5 lop module, MC/PE version, nLogin & MSPT"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        boolean isAdmin = sender.hasPermission("soracheck.admin");
        boolean isAlerts = sender.hasPermission("soracheck.alerts");
        if (!isAdmin && !isAlerts) return out;

        if (args.length == 1) {
            List<String> subs = new ArrayList<>(List.of("alerts", "info", "watchlist", "audit", "strikes", "status"));
            if (isAdmin) subs.addAll(List.of("check", "debug", "reset", "resetbreaker", "reload"));
            String arg0 = args[0].toLowerCase(Locale.ROOT);
            for (String s : subs) {
                if (s.startsWith(arg0)) out.add(s);
            }
        } else if (args.length == 2) {
            if (isAdmin && args[0].equalsIgnoreCase("debug")) {
                for (String opt : List.of("on", "off")) {
                    if (opt.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(opt);
                }
            } else if (args[0].equalsIgnoreCase("info")
                    || args[0].equalsIgnoreCase("audit")
                    || args[0].equalsIgnoreCase("strikes")
                    || (isAdmin && (args[0].equalsIgnoreCase("check") || args[0].equalsIgnoreCase("reset")))) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (sender instanceof Player sp && !sp.canSee(p)) continue;
                    if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) out.add(p.getName());
                }
            }
        } else if (args.length == 3 && isAdmin && args[0].equalsIgnoreCase("check")) {
            if ("--force".startsWith(args[2].toLowerCase(Locale.ROOT))) out.add("--force");
        }
        return out;
    }
}
