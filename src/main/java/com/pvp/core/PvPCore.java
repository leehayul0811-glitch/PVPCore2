package com.pvp.core;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;

public final class PvPCore extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final Map<UUID, Long> tagUntil = new HashMap<>();
    private final Map<UUID, UUID> lastAttacker = new HashMap<>();
    private final Map<UUID, Integer> streaks = new HashMap<>();
    private final Map<String, Long> recentKills = new HashMap<>();

    private File statsFile;
    private YamlConfiguration stats;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        statsFile = new File(getDataFolder(), "stats.yml");
        stats = YamlConfiguration.loadConfiguration(statsFile);

        Bukkit.getPluginManager().registerEvents(this, this);

        Bukkit.getScheduler().runTaskTimer(this, this::tickCombat, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::saveStats, 20L * 300, 20L * 300);

        getLogger().info("PvPCore 활성화 완료");
    }

    @Override
    public void onDisable() {
        saveStats();
    }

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
        }
        return false;
    }
                  }
