package pl.zmianka;

import net.md_5.bungee.api.ChatColor;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.awt.Color;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ZmiankaPlugin extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {

    private static final Pattern HEX = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    private static ZmiankaPlugin instance;

    private BossBar bar;
    private BukkitTask tickTask;
    private BukkitTask scheduleTask;

    private boolean active = false;
    private boolean autoEnabled = true;
    private long endMillis;
    private long totalMillis;
    private String lastKey = "";
    private boolean warned60 = false;
    private int lastBeepSecond = -1;

    private double phase = 0.0;
    private List<Color> normalColors = new ArrayList<>();
    private List<Color> warningColors = new ArrayList<>();

    /** API dla innych pluginow: czy zmianka aktualnie trwa. */
    public static boolean isActive() {
        return instance != null && instance.active;
    }

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        loadSettings();
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("zmianka").setExecutor(this);
        getCommand("zmianka").setTabCompleter(this);
        startScheduler();
        getLogger().info("SzczesliwaZmianka wlaczony.");
    }

    @Override
    public void onDisable() {
        if (active) {
            finish(true, true);
        }
        if (scheduleTask != null) scheduleTask.cancel();
        instance = null;
    }

    private void loadSettings() {
        reloadConfig();
        autoEnabled = getConfig().getBoolean("auto-enabled", true);
        normalColors = parseColors(getConfig().getStringList("bossbar.gradient"),
                Arrays.asList(Color.decode("#FFD700"), Color.decode("#FF8C00")));
        warningColors = parseColors(getConfig().getStringList("bossbar.warning-gradient"),
                Arrays.asList(Color.decode("#FF0000"), Color.decode("#FFFFFF")));
    }

    private List<Color> parseColors(List<String> raw, List<Color> fallback) {
        List<Color> out = new ArrayList<>();
        for (String s : raw) {
            try {
                out.add(Color.decode(s.trim()));
            } catch (Exception e) {
                getLogger().warning("Niepoprawny kolor w configu: " + s);
            }
        }
        return out.size() >= 2 ? out : fallback;
    }

    // ===================== AUTOMAT =====================

    private void startScheduler() {
        if (scheduleTask != null) scheduleTask.cancel();
        scheduleTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!autoEnabled || active) return;
            ZoneId zone;
            try {
                zone = ZoneId.of(getConfig().getString("timezone", "Europe/Warsaw"));
            } catch (Exception e) {
                zone = ZoneId.of("Europe/Warsaw");
            }
            ZonedDateTime now = ZonedDateTime.now(zone);
            String hm = now.format(HM);
            if (getConfig().getStringList("times").contains(hm)) {
                String key = now.toLocalDate() + " " + hm;
                if (!key.equals(lastKey)) {
                    lastKey = key;
                    start(getConfig().getInt("duration-minutes", 10));
                }
            }
        }, 20L, 20L);
    }

    // ===================== START / KONIEC =====================

    public boolean start(int minutes) {
        if (active) return false;
        if (minutes < 1) minutes = 1;
        active = true;
        totalMillis = minutes * 60_000L;
        endMillis = System.currentTimeMillis() + totalMillis;
        warned60 = false;
        lastBeepSecond = -1;
        phase = 0.0;

        BarColor color = parseEnum(BarColor.class, getConfig().getString("bossbar.color"), BarColor.YELLOW);
        BarStyle style = parseEnum(BarStyle.class, getConfig().getString("bossbar.style"), BarStyle.SOLID);
        bar = Bukkit.createBossBar("", color, style);
        bar.setProgress(1.0);
        for (Player p : Bukkit.getOnlinePlayers()) bar.addPlayer(p);

        runCommands(getConfig().getStringList("start-commands"));

        for (String line : getConfig().getStringList("messages.start-broadcast")) {
            Bukkit.broadcastMessage(color(line.replace("{minutes}", String.valueOf(minutes))));
        }
        String title = color(getConfig().getString("messages.start-title", ""));
        String sub = color(getConfig().getString("messages.start-subtitle", ""));
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.sendTitle(title, sub, 6, 80, 12);
        }
        playSound("sounds.start", 1f, 1f);

        tickTask = Bukkit.getScheduler().runTaskTimer(this, this::tick, 0L, 2L);
        return true;
    }

    public boolean stop() {
        if (!active) return false;
        finish(true, false);
        return true;
    }

    private void finish(boolean aborted, boolean silent) {
        active = false;
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        if (bar != null) {
            bar.removeAll();
            bar = null;
        }
        runCommands(getConfig().getStringList("end-commands"));
        if (silent) return;
        String prefix = getConfig().getString("messages.prefix", "");
        if (aborted) {
            Bukkit.broadcastMessage(color(prefix + getConfig().getString("messages.stopped", "")));
            playSound("sounds.warning", 1f, 0.5f);
        } else {
            Bukkit.broadcastMessage(color(prefix + getConfig().getString("messages.end", "")));
            playSound("sounds.end", 1f, 1f);
        }
    }

    // ===================== TICK (animacja bossbara) =====================

    private void tick() {
        if (!active || bar == null) return;
        long remaining = endMillis - System.currentTimeMillis();
        if (remaining <= 0) {
            finish(false, false);
            return;
        }
        int secs = (int) Math.ceil(remaining / 1000.0);
        int warnAt = getConfig().getInt("bossbar.warning-seconds", 60);
        boolean warning = secs <= warnAt;

        phase = (phase + getConfig().getDouble("bossbar.animation-speed", 0.015) * (warning ? 3 : 1)) % 1.0;

        bar.setProgress(Math.max(0.0, Math.min(1.0, remaining / (double) totalMillis)));
        if (warning) {
            bar.setColor(parseEnum(BarColor.class, getConfig().getString("bossbar.warning-color"), BarColor.RED));
        }

        String titleText = getConfig().getString("bossbar.title-text", "SZCZĘŚLIWA ZMIANKA");
        String grad = gradient(titleText, warning ? warningColors : normalColors, phase,
                getConfig().getBoolean("bossbar.bold", true));
        String format = color(getConfig().getString("bossbar.format", "{title} &8| &f{time}"));
        int percent = (int) Math.round(remaining * 100.0 / totalMillis);
        String text = format
                .replace("{title}", grad)
                .replace("{time}", formatTime(secs))
                .replace("{bonus}", color(getConfig().getString("bonus-text", "")))
                .replace("{percent}", String.valueOf(percent));
        bar.setTitle(text);

        // ostrzezenie 60 s
        if (!warned60 && secs <= warnAt && warnAt > 0) {
            warned60 = true;
            String prefix = getConfig().getString("messages.prefix", "");
            Bukkit.broadcastMessage(color(prefix + getConfig().getString("messages.warning", "")
                    .replace("{seconds}", String.valueOf(secs))));
        }
        // pikanie w ostatnich 5 sekundach
        if (secs <= 5 && secs != lastBeepSecond) {
            lastBeepSecond = secs;
            playSound("sounds.warning", 1f, 1.5f);
        }
    }

    // ===================== NARZEDZIA =====================

    private String gradient(String text, List<Color> colors, double phase, boolean bold) {
        StringBuilder sb = new StringBuilder();
        int n = text.length();
        int segs = colors.size(); // cyklicznie: ostatni -> pierwszy
        for (int i = 0; i < n; i++) {
            double t = ((double) i / Math.max(1, n) + phase) % 1.0;
            double pos = t * segs;
            int idx = (int) Math.floor(pos) % segs;
            double frac = pos - Math.floor(pos);
            Color a = colors.get(idx);
            Color b = colors.get((idx + 1) % segs);
            int r = (int) Math.round(a.getRed() + (b.getRed() - a.getRed()) * frac);
            int g = (int) Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * frac);
            int bl = (int) Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * frac);
            sb.append(ChatColor.of(new Color(r, g, bl)));
            if (bold) sb.append(ChatColor.BOLD);
            sb.append(text.charAt(i));
        }
        return sb.toString();
    }

    private String formatTime(int secs) {
        return String.format("%d:%02d", secs / 60, secs % 60);
    }

    private String color(String s) {
        if (s == null) return "";
        Matcher m = HEX.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, ChatColor.of("#" + m.group(1)).toString());
        }
        m.appendTail(sb);
        return ChatColor.translateAlternateColorCodes('&', sb.toString());
    }

    private void runCommands(List<String> cmds) {
        for (String c : cmds) {
            if (c == null || c.trim().isEmpty()) continue;
            String cmd = c.startsWith("/") ? c.substring(1) : c;
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
        }
    }

    private void playSound(String path, float vol, float pitch) {
        String name = getConfig().getString(path, "");
        if (name == null || name.isEmpty()) return;
        try {
            Sound sound = Sound.valueOf(name.toUpperCase());
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.playSound(p.getLocation(), sound, vol, pitch);
            }
        } catch (IllegalArgumentException e) {
            getLogger().warning("Nieznany dzwiek w configu: " + name);
        }
    }

    private <T extends Enum<T>> T parseEnum(Class<T> type, String value, T def) {
        if (value == null) return def;
        try {
            return Enum.valueOf(type, value.toUpperCase());
        } catch (IllegalArgumentException e) {
            return def;
        }
    }

    private String msg(String key) {
        return color(getConfig().getString("messages.prefix", "") + getConfig().getString("messages." + key, ""));
    }

    // ===================== EVENTY =====================

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (active && bar != null) {
            bar.addPlayer(e.getPlayer());
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (active && e.getPlayer().isOnline()) {
                    e.getPlayer().sendMessage(msg("join"));
                }
            }, 40L);
        }
    }

    // ===================== KOMENDY =====================

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("zmianka.admin")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage(color(getConfig().getString("messages.usage", "")));
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "start": {
                if (active) {
                    sender.sendMessage(msg("already-running"));
                    return true;
                }
                int minutes = getConfig().getInt("duration-minutes", 10);
                if (args.length > 1) {
                    try {
                        minutes = Integer.parseInt(args[1]);
                    } catch (NumberFormatException ex) {
                        sender.sendMessage(color("&cPodaj liczbę minut, np. /zmianka start 5"));
                        return true;
                    }
                }
                start(minutes);
                sender.sendMessage(msg("started"));
                return true;
            }
            case "stop":
                if (!stop()) sender.sendMessage(msg("not-running"));
                else sender.sendMessage(msg("stop-ok"));
                return true;
            case "on":
                autoEnabled = true;
                getConfig().set("auto-enabled", true);
                saveConfig();
                sender.sendMessage(msg("auto-on"));
                return true;
            case "off":
                autoEnabled = false;
                getConfig().set("auto-enabled", false);
                saveConfig();
                sender.sendMessage(msg("auto-off"));
                return true;
            case "reload":
                loadSettings();
                startScheduler();
                sender.sendMessage(msg("reloaded"));
                return true;
            case "status": {
                sender.sendMessage(color("&7Automat: " + (autoEnabled ? "&awłączony" : "&cwyłączony")));
                if (active) {
                    int left = (int) Math.max(0, (endMillis - System.currentTimeMillis()) / 1000);
                    sender.sendMessage(color("&7Zmianka: &atrwa &7(pozostało &e" + formatTime(left) + "&7)"));
                } else {
                    sender.sendMessage(color("&7Zmianka: &cnie trwa"));
                }
                sender.sendMessage(color("&7Godziny: &e" + String.join("&7, &e", getConfig().getStringList("times"))));
                return true;
            }
            default:
                sender.sendMessage(color(getConfig().getString("messages.usage", "")));
                return true;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("zmianka.admin")) return new ArrayList<>();
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            for (String s : Arrays.asList("start", "stop", "status", "on", "off", "reload")) {
                if (s.startsWith(args[0].toLowerCase())) out.add(s);
            }
            return out;
        }
        return new ArrayList<>();
    }
}
