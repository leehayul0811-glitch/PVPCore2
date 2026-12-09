package com.pvp.core;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.*;

public final class PvPCore extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private enum Phase { IDLE, RESOURCE, PVP }

    private final Map<UUID, Long> tagUntil = new HashMap<>();
    private final Map<UUID, UUID> lastAttacker = new HashMap<>();
    private final Map<UUID, Integer> streaks = new HashMap<>();
    private final Map<String, Long> recentKills = new HashMap<>();

    private File statsFile;
    private YamlConfiguration stats;

    // ===== 게임 상태 =====
    private Phase phase = Phase.IDLE;
    private World gameWorld;
    private int resourceTotal;
    private int resourceLeft;
    private BossBar bar;
    private BukkitTask gameTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        FileConfiguration cfg = getConfig();
        cfg.addDefault("game.resource-minutes", 15);
        cfg.addDefault("game.border.start-radius", 2000);
        cfg.addDefault("game.border.shrink-radius", 200);
        cfg.addDefault("game.border.shrink-interval-seconds", 180);
        cfg.addDefault("game.border.min-radius", 50);
        cfg.addDefault("game.border.damage-per-second", 2.0);
        cfg.addDefault("game.center.world", "");
        cfg.addDefault("game.center.x", 0.0);
        cfg.addDefault("game.center.z", 0.0);
        cfg.options().copyDefaults(true);
        saveConfig();

        statsFile = new File(getDataFolder(), "stats.yml");
        stats = YamlConfiguration.loadConfiguration(statsFile);

        Bukkit.getPluginManager().registerEvents(this, this);

        Bukkit.getScheduler().runTaskTimer(this, this::tickCombat, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::saveStats, 20L * 300, 20L * 300);

        getLogger().info("PvPCore 활성화 완료");
    }

    @Override
    public void onDisable() {
        if (phase != Phase.IDLE) {
            endGame(false);
        }
        saveStats();
    }

    // ───────────────────────── 게임 (자원시간 / PvP / 자기장) ─────────────────────────

    private static String fmt(int s) {
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    private void startGame(CommandSender sender, int minutes) {
        if (phase != Phase.IDLE) {
            sender.sendMessage(LEGACY.deserialize("&c이미 게임이 진행 중입니다. /pvpgame stop 으로 종료하세요."));
            return;
        }

        World w;
        double cx;
        double cz;
        String cw = getConfig().getString("game.center.world", "");
        if (cw != null && !cw.isEmpty() && Bukkit.getWorld(cw) != null) {
            w = Bukkit.getWorld(cw);
            cx = getConfig().getDouble("game.center.x");
            cz = getConfig().getDouble("game.center.z");
        } else {
            w = (sender instanceof Player p) ? p.getWorld() : Bukkit.getWorlds().get(0);
            cx = w.getSpawnLocation().getX();
            cz = w.getSpawnLocation().getZ();
        }
        gameWorld = w;

        double startRadius = getConfig().getDouble("game.border.start-radius", 2000);
        WorldBorder wb = w.getWorldBorder();
        wb.setCenter(cx, cz);
        wb.setSize(startRadius * 2.0);
        wb.setDamageBuffer(0);
        wb.setDamageAmount(getConfig().getDouble("game.border.damage-per-second", 2.0));
        wb.setWarningDistance(20);

        phase = Phase.RESOURCE;
        resourceTotal = minutes * 60;
        resourceLeft = resourceTotal;

        bar = BossBar.bossBar(
                Component.text("자원시간 " + fmt(resourceLeft) + " | 모든 피해 무효", NamedTextColor.GREEN),
                1.0f, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.showBossBar(bar);
        }

        Bukkit.broadcast(LEGACY.deserialize("&a[PvP] 자원시간이 시작되었습니다! (" + minutes + "분)"));
        Bukkit.broadcast(LEGACY.deserialize("&a[PvP] 이 시간 동안은 어떤 피해도 받지 않습니다. 자기장 반지름: " + (int) startRadius + "블록"));

        gameTask = Bukkit.getScheduler().runTaskTimer(this, this::tickGame, 20L, 20L);
    }

    private void tickGame() {
        if (phase == Phase.RESOURCE) {
            resourceLeft--;
            if (resourceLeft <= 0) {
                startPvp();
                return;
            }
            bar.name(Component.text("자원시간 " + fmt(resourceLeft) + " | 모든 피해 무효", NamedTextColor.GREEN));
            bar.progress(Math.max(0f, Math.min(1f, (float) resourceLeft / resourceTotal)));

            if (resourceLeft == 300 || resourceLeft == 60 || resourceLeft == 30
                    || resourceLeft == 10 || resourceLeft <= 5) {
                Bukkit.broadcast(LEGACY.deserialize("&e[PvP] 자원시간 종료까지 &f" + fmt(resourceLeft)));
            }
        } else if (phase == Phase.PVP) {
            double startR = getConfig().getDouble("game.border.start-radius", 2000);
            double minR = getConfig().getDouble("game.border.min-radius", 50);
            double radius = gameWorld.getWorldBorder().getSize() / 2.0;
            bar.name(Component.text("PvP 진행 중 | 자기장 반지름 " + (int) radius + "블록", NamedTextColor.RED));
            double prog = (startR - minR) <= 0 ? 0 : (radius - minR) / (startR - minR);
            bar.progress((float) Math.max(0.0, Math.min(1.0, prog)));
        }
    }

    private void startPvp() {
        phase = Phase.PVP;

        Title title = Title.title(
                Component.text("PvP 시작!", NamedTextColor.RED, TextDecoration.BOLD),
                Component.text("자기장이 줄어들기 시작합니다", NamedTextColor.YELLOW),
                Title.Times.times(Duration.ofMillis(300), Duration.ofSeconds(3), Duration.ofMillis(700)));
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.showTitle(title);
            p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 1.0f, 1.0f);
        }
        Bukkit.broadcast(LEGACY.deserialize("&c[PvP] PvP 시작! 이제부터 모든 피해가 적용됩니다."));

        bar.color(BossBar.Color.RED);

        // 3분(기본)마다 반지름 200씩 일정한 속도로 줄어들게 계산
        WorldBorder wb = gameWorld.getWorldBorder();
        double minR = getConfig().getDouble("game.border.min-radius", 50);
        double step = Math.max(1.0, getConfig().getDouble("game.border.shrink-radius", 200));
        double interval = getConfig().getDouble("game.border.shrink-interval-seconds", 180);
        double current = wb.getSize() / 2.0;
        if (current > minR) {
            long secs = (long) Math.ceil((current - minR) / step * interval);
            wb.setSize(minR * 2.0, secs);
        }
    }

    private void endGame(boolean announce) {
        if (gameTask != null) {
            gameTask.cancel();
            gameTask = null;
        }
        if (bar != null) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.hideBossBar(bar);
            }
            bar = null;
        }
        if (gameWorld != null) {
            gameWorld.getWorldBorder().reset();
        }
        phase = Phase.IDLE;
        if (announce) {
            Bukkit.broadcast(LEGACY.deserialize("&e[PvP] 게임이 종료되었습니다."));
        }
    }

    // 자원시간에는 어떤 피해도 받지 않음
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnyDamage(EntityDamageEvent e) {
        if (phase != Phase.RESOURCE) return;
        if (!(e.getEntity() instanceof Player p)) return;
        e.setCancelled(true);
        if (e.getCause() == EntityDamageEvent.DamageCause.VOID) {
            p.teleport(p.getWorld().getSpawnLocation());
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (phase != Phase.IDLE && bar != null) {
            e.getPlayer().showBossBar(bar);
        }
    }

    // ───────────────────────── 전투 태그 ─────────────────────────

    private boolean isTagged(Player p) {
        Long until = tagUntil.get(p.getUniqueId());
        return until != null && until > System.currentTimeMillis();
    }

    private void tag(Player p, Player other) {
        boolean was = isTagged(p);
        long ms = getConfig().getInt("combat.seconds", 15) * 1000L;
        tagUntil.put(p.getUniqueId(), System.currentTimeMillis() + ms);
        lastAttacker.put(p.getUniqueId(), other.getUniqueId());
        if (!was) {
            p.sendMessage(LEGACY.deserialize("&c[PvP] 전투 시작! 지금 나가면 사망 처리됩니다."));
        }
    }

    private void tickCombat() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<UUID, Long>> it = tagUntil.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Long> en = it.next();
            Player p = Bukkit.getPlayer(en.getKey());
            if (en.getValue() <= now) {
                it.remove();
                if (p != null) {
                    p.sendActionBar(Component.text("전투 종료! 이제 안전합니다.", NamedTextColor.GREEN));
                }
            } else if (p != null) {
                long sec = (en.getValue() - now + 999) / 1000;
                p.sendActionBar(Component.text("전투 중 " + sec + "초", NamedTextColor.RED));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;

        Player attacker = null;
        if (e.getDamager() instanceof Player p) {
            attacker = p;
        } else if (e.getDamager() instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            attacker = p;
        }
        if (attacker == null || attacker.equals(victim)) return;

        tag(victim, attacker);
        tag(attacker, victim);
    }

    @EventHandler
    public void onCommand(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (!isTagged(p) || p.hasPermission("pvp.admin")) return;

        String raw = e.getMessage().substring(1).split(" ")[0].toLowerCase();
        if (raw.contains(":")) raw = raw.substring(raw.indexOf(':') + 1);

        List<String> blocked = getConfig().getStringList("combat.blocked-commands");
        if (blocked.contains(raw)) {
            e.setCancelled(true);
            p.sendMessage(LEGACY.deserialize("&c[PvP] 전투 중에는 사용할 수 없는 명령어입니다."));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        if (isTagged(p) && getConfig().getBoolean("combat.kill-on-logout", true)) {
            Bukkit.broadcast(LEGACY.deserialize("&c[PvP] &f" + p.getName() + " &c님이 전투 중 퇴장하여 사망 처리되었습니다."));
            p.setHealth(0.0);
        }
        tagUntil.remove(p.getUniqueId());
        lastAttacker.remove(p.getUniqueId());
    }

    // ───────────────────────── 킬 / 데스 처리 ─────────────────────────

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        Player killer = victim.getKiller();

        if (killer == null && isTagged(victim)) {
            UUID id = lastAttacker.get(victim.getUniqueId());
            if (id != null) killer = Bukkit.getPlayer(id);
        }

        add(victim.getUniqueId(), victim.getName(), "deaths", 1);
        streaks.put(victim.getUniqueId(), 0);
        tagUntil.remove(victim.getUniqueId());
        lastAttacker.remove(victim.getUniqueId());

        if (killer == null || killer.equals(victim)) return;

        add(killer.getUniqueId(), killer.getName(), "kills", 1);
        int streak = streaks.merge(killer.getUniqueId(), 1, Integer::sum);
        if (streak > get(killer.getUniqueId(), "best-streak")) {
            stats.set("players." + killer.getUniqueId() + ".best-streak", streak);
        }

        String key = killer.getUniqueId() + ":" + victim.getUniqueId();
        long now = System.currentTimeMillis();
        long cooldown = getConfig().getInt("rewards.same-victim-cooldown-seconds", 300) * 1000L;
        Long last = recentKills.get(key);
        boolean farming = last != null && now - last < cooldown;
        recentKills.put(key, now);

        if (farming) {
            killer.sendMessage(LEGACY.deserialize("&e[PvP] 같은 상대를 짧은 시간 안에 반복해서 처치하면 보상이 없습니다."));
            return;
        }

        runRewards("rewards.kill-commands", killer, victim);

        int every = getConfig().getInt("rewards.streak-every", 5);
        if (every > 0 && streak % every == 0) {
            Bukkit.broadcast(LEGACY.deserialize("&6[PvP] &f" + killer.getName() + " &6님이 &c" + streak + "연속 킬&6을 달성했습니다!"));
            runRewards("rewards.streak-commands", killer, victim);
        }
    }

    private void runRewards(String path, Player killer, Player victim) {
        for (String cmd : getConfig().getStringList(path)) {
            String c = cmd.replace("%killer%", killer.getName())
                          .replace("%victim%", victim.getName());
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c);
        }
    }

    // ───────────────────────── 전적 저장 ─────────────────────────

    private int get(UUID id, String key) {
        return stats.getInt("players." + id + "." + key, 0);
    }

    private void add(UUID id, String name, String key, int n) {
        String base = "players." + id;
        stats.set(base + ".name", name);
        stats.set(base + "." + key, get(id, key) + n);
    }

    private void saveStats() {
        try {
            stats.save(statsFile);
        } catch (IOException ex) {
            getLogger().warning("stats.yml 저장 실패: " + ex.getMessage());
        }
    }

    // ───────────────────────── 명령어 ─────────────────────────

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        switch (cmd.getName().toLowerCase()) {
            case "stats" -> {
                Player target = null;
                if (args.length >= 1) {
                    target = Bukkit.getPlayerExact(args[0]);
                    if (target == null) {
                        sender.sendMessage(LEGACY.deserialize("&c접속 중인 플레이어를 찾을 수 없습니다."));
                        return true;
                    }
                } else if (sender instanceof Player p) {
                    target = p;
                } else {
                    sender.sendMessage("플레이어 이름을 입력하세요.");
                    return true;
                }
                UUID id = target.getUniqueId();
                int k = get(id, "kills"), d = get(id, "deaths");
                double kdr = d == 0 ? k : Math.round((double) k / d * 100.0) / 100.0;
                sender.sendMessage(LEGACY.deserialize("&6===== &f" + target.getName() + " 전적 &6====="));
                sender.sendMessage(LEGACY.deserialize("&e킬: &f" + k + "  &e데스: &f" + d + "  &eKDR: &f" + kdr));
                sender.sendMessage(LEGACY.deserialize("&e현재 연속킬: &f" + streaks.getOrDefault(id, 0)
                        + "  &e최고 연속킬: &f" + get(id, "best-streak")));
                return true;
            }
            case "top" -> {
                ConfigurationSection sec = stats.getConfigurationSection("players");
                if (sec == null || sec.getKeys(false).isEmpty()) {
                    sender.sendMessage(LEGACY.deserialize("&7아직 기록이 없습니다."));
                    return true;
                }
                List<String> ids = new ArrayList<>(sec.getKeys(false));
                ids.sort((a, b) -> sec.getInt(b + ".kills", 0) - sec.getInt(a + ".kills", 0));
                sender.sendMessage(LEGACY.deserialize("&6===== 킬 랭킹 TOP 10 ====="));
                for (int i = 0; i < Math.min(10, ids.size()); i++) {
                    String id = ids.get(i);
                    sender.sendMessage(LEGACY.deserialize("&e" + (i + 1) + ". &f"
                            + sec.getString(id + ".name", "?") + " &7- &c" + sec.getInt(id + ".kills", 0) + "킬"));
                }
                return true;
            }
            case "pvpreload" -> {
                reloadConfig();
                sender.sendMessage(LEGACY.deserialize("&aPvPCore 설정을 다시 불러왔습니다."));
                return true;
            }
            case "pvpgame" -> {
                if (!sender.hasPermission("pvp.admin")) {
                    sender.sendMessage(LEGACY.deserialize("&c권한이 없습니다."));
                    return true;
                }
                String sub = args.length > 0 ? args[0].toLowerCase() : "";
                if (sub.equals("start")) {
                    int min = getConfig().getInt("game.resource-minutes", 15);
                    if (args.length > 1) {
                        try {
                            min = Integer.parseInt(args[1]);
                        } catch (NumberFormatException ex) {
                            sender.sendMessage(LEGACY.deserialize("&c분(숫자)을 입력하세요. 예: /pvpgame start 20"));
                            return true;
                        }
                    }
                    if (min < 1) min = 1;
                    startGame(sender, min);
                } else if (sub.equals("stop")) {
                    if (phase == Phase.IDLE) {
                        sender.sendMessage(LEGACY.deserialize("&c진행 중인 게임이 없습니다."));
                    } else {
                        endGame(true);
                    }
                } else if (sub.equals("skip")) {
                    if (phase == Phase.RESOURCE) {
                        startPvp();
                    } else {
                        sender.sendMessage(LEGACY.deserialize("&c자원시간이 아닙니다."));
                    }
                } else if (sub.equals("status")) {
                    sender.sendMessage(LEGACY.deserialize("&6[PvP] 단계: &f" + phase));
                    if (phase == Phase.RESOURCE) {
                        sender.sendMessage(LEGACY.deserialize("&6남은 자원시간: &f" + fmt(resourceLeft)));
                    }
                    if (phase != Phase.IDLE && gameWorld != null) {
                        sender.sendMessage(LEGACY.deserialize("&6자기장 반지름: &f"
                                + (int) (gameWorld.getWorldBorder().getSize() / 2.0) + "블록"));
                    }
                } else if (sub.equals("setcenter")) {
                    if (sender instanceof Player p) {
                        getConfig().set("game.center.world", p.getWorld().getName());
                        getConfig().set("game.center.x", p.getLocation().getX());
                        getConfig().set("game.center.z", p.getLocation().getZ());
                        saveConfig();
                        sender.sendMessage(LEGACY.deserialize("&a자기장 중심을 현재 위치로 설정했습니다."));
                    } else {
                        sender.sendMessage("게임 안에서만 사용할 수 있습니다.");
                    }
                } else {
                    sender.sendMessage(LEGACY.deserialize("&e/pvpgame <start [분] | stop | skip | status | setcenter>"));
                }
                return true;
            }
        }
        return false;
    }
            }
