package ru.nosmiworld;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NosmiAC extends JavaPlugin implements Listener {

    private final Map<UUID, Map<String, Integer>> violations = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> airStuckTicks = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> perfectHits = new ConcurrentHashMap<>();
    private final Map<UUID, Float> lastYaw = new ConcurrentHashMap<>();
    private final Set<UUID> punishing = ConcurrentHashMap.newKeySet();

    private static final Pattern HEX_PATTERN = Pattern.compile("&#([A-Fa-f0-9]{6})");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("NosmiAC v1.0 успешно запущен!");
    }

    private boolean isExempt(Player p) {
        return p.isOp() || p.hasPermission("nosmiac.bypass")
                || p.getGameMode() == GameMode.CREATIVE
                || p.getGameMode() == GameMode.SPECTATOR
                || punishing.contains(p.getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCombat(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player attacker)) return;
        if (!(event.getEntity() instanceof LivingEntity target)) return;
        if (isExempt(attacker)) return;

        Location eye = attacker.getEyeLocation();
        BoundingBox box = target.getBoundingBox().expand(0.15);

        // 1. Проверка REACH (> 3.5 блоков)
        if (getConfig().getBoolean("checks.reach.enabled", true)) {
            double maxDist = getConfig().getDouble("checks.reach.max-distance", 3.55);
            double dist = distanceToBox(eye.toVector(), box);
            if (dist > maxDist) {
                event.setCancelled(true);
                flag(attacker, "Reach (" + String.format(Locale.US, "%.2f", dist) + "m)",
                        getConfig().getInt("checks.reach.max-vl", 5));
                return;
            }
        }

        // 2. Проверка WALLHIT (удары через стены)
        if (getConfig().getBoolean("checks.wallhit.enabled", true)) {
            Vector targetCenter = box.getCenter();
            Vector dir = targetCenter.clone().subtract(eye.toVector());
            double len = dir.length();
            if (len > 0.3) {
                RayTraceResult blockHit = attacker.getWorld().rayTraceBlocks(
                        eye, dir.normalize(), len - 0.2, FluidCollisionMode.NEVER, true
                );
                if (blockHit != null && blockHit.getHitBlock() != null && blockHit.getHitBlock().getType().isSolid()) {
                    event.setCancelled(true);
                    flag(attacker, "WallHit", getConfig().getInt("checks.wallhit.max-vl", 4));
                    return;
                }
            }
        }

        // 3. Жесткая проверка AIM / KILLAURA (угол + резкие снапы + серия попаданий)
        if (getConfig().getBoolean("checks.aim.enabled", true)) {
            Vector toTarget = box.getCenter().subtract(eye.toVector()).normalize();
            Vector lookDir = eye.getDirection().normalize();
            double angle = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, lookDir.dot(toTarget)))));

            float prevYaw = lastYaw.getOrDefault(attacker.getUniqueId(), eye.getYaw());
            float yawDiff = Math.abs(wrapAngle(eye.getYaw() - prevYaw));
            lastYaw.put(attacker.getUniqueId(), eye.getYaw());

            double maxAngle = getConfig().getDouble("checks.aim.max-angle", 65.0);
            if (angle > maxAngle) {
                event.setCancelled(true);
                flag(attacker, "KillAura (Angle)", getConfig().getInt("checks.aim.max-vl", 8));
                return;
            }

            if (yawDiff > 115.0 && angle < 12.0) {
                event.setCancelled(true);
                flag(attacker, "AimSnap", getConfig().getInt("checks.aim.max-vl", 8));
                return;
            }

            // Подсчет серии точных попаданий и микро-фриз при подозрении
            if (angle < 15.0) {
                int streak = perfectHits.getOrDefault(attacker.getUniqueId(), 0) + 1;
                perfectHits.put(attacker.getUniqueId(), streak);

                int freezeLimit = getConfig().getInt("checks.aim.combo-freeze-threshold", 6);
                if (streak >= freezeLimit) {
                    // Микро-фриз читера
                    attacker.setVelocity(new Vector(0, -0.15, 0));
                    attacker.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 12, 3, false, false));
                    if (streak % 2 == 0) {
                        flag(attacker, "AimBot (Streak " + streak + ")", getConfig().getInt("checks.aim.max-vl", 8));
                    }
                }
            } else {
                perfectHits.put(attacker.getUniqueId(), 0);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();

        // Если идет анимация бана — запрещаем двигаться по X и Z (только взлет от левитации)
        if (punishing.contains(player.getUniqueId())) {
            Location from = event.getFrom();
            Location to = event.getTo();
            if (from.getX() != to.getX() || from.getZ() != to.getZ()) {
                Location locked = from.clone();
                locked.setY(to.getY());
                locked.setYaw(to.getYaw());
                locked.setPitch(to.getPitch());
                event.setTo(locked);
            }
            return;
        }

        if (isExempt(player)) return;

        // 4. Проверка AIR STUCK (зависание в воздухе)
        if (getConfig().getBoolean("checks.airstuck.enabled", true)) {
            if (player.isFlying() || player.isGliding() || player.isInWater() || player.isClimbing()
                    || player.isInsideVehicle() || player.hasPotionEffect(PotionEffectType.LEVITATION)
                    || player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
                airStuckTicks.remove(player.getUniqueId());
                return;
            }

            boolean onGround = player.getLocation().clone().subtract(0, 0.15, 0).getBlock().getType().isSolid()
                    || player.getLocation().clone().subtract(0, 0.6, 0).getBlock().getType().isSolid();

            if (!onGround) {
                double dy = Math.abs(event.getTo().getY() - event.getFrom().getY());
                if (dy < 0.0005) {
                    int ticks = airStuckTicks.getOrDefault(player.getUniqueId(), 0) + 1;
                    airStuckTicks.put(player.getUniqueId(), ticks);

                    int maxTicks = getConfig().getInt("checks.airstuck.max-air-ticks", 28);
                    if (ticks >= maxTicks) {
                        airStuckTicks.put(player.getUniqueId(), 0);
                        event.setCancelled(true);
                        flag(player, "AirStuck", getConfig().getInt("checks.airstuck.max-vl", 5));
                    }
                } else {
                    airStuckTicks.put(player.getUniqueId(), 0);
                }
            } else {
                airStuckTicks.remove(player.getUniqueId());
            }
        }
    }

    private void flag(Player player, String checkName, int maxVl) {
        if (punishing.contains(player.getUniqueId())) return;

        Map<String, Integer> pVl = violations.computeIfAbsent(player.getUniqueId(), k -> new ConcurrentHashMap<>());
        String baseKey = checkName.split(" ")[0];
        int current = pVl.getOrDefault(baseKey, 0) + 1;
        pVl.put(baseKey, current);

        String alert = getConfig().getString("messages.alert", "")
                .replace("%player%", player.getName())
                .replace("%check%", checkName)
                .replace("%vl%", String.valueOf(current))
                .replace("%max%", String.valueOf(maxVl));

        Component alertComp = color(alert);
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.isOp() || staff.hasPermission("nosmiac.alerts")) {
                staff.sendMessage(alertComp);
            }
        }

        if (current >= maxVl) {
            executeHolyWorldBan(player, checkName);
        }
    }

    private void executeHolyWorldBan(Player player, String checkName) {
        punishing.add(player.getUniqueId());
        violations.remove(player.getUniqueId());

        // Заморозка + Левитация + Слепота
        player.setVelocity(new Vector(0, 0.25, 0));
        player.addPotionEffect(new PotionEffect(PotionEffectType.LEVITATION, 80, 2, false, false));
        player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 80, 1, false, false));
        player.getWorld().strikeLightningEffect(player.getLocation());
                player.getWorld().playSound(player.getLocation(), Sound.ENTITY_WITHER_SPAWN, 1.0f, 1.0f);

        // Собираем все вещи игрока и разбрасываем в разные стороны
        List<ItemStack> allItems = new ArrayList<>();
        for (ItemStack item : player.getInventory().getContents()) {
            if (item != null && item.getType() != Material.AIR) {
                allItems.add(item.clone());
            }
        }
        player.getInventory().clear();
        player.getInventory().setArmorContents(new ItemStack[4]);
        player.getInventory().setItemInOffHand(null);

        Random rnd = new Random();
        for (ItemStack stack : allItems) {
            Item dropped = player.getWorld().dropItem(player.getLocation().add(0, 1.0, 0), stack);
            Vector scatter = new Vector(
                    (rnd.nextDouble() - 0.5) * 1.1,
                    0.35 + rnd.nextDouble() * 0.45,
                    (rnd.nextDouble() - 0.5) * 1.1
            );
            dropped.setVelocity(scatter);
            dropped.setPickupDelay(40);
        }

        // Через 2.5 секунды полета и разлета лута — выдаем бан на 3 дня
        new BukkitRunnable() {
            @Override
            public void run() {
                punishing.remove(player.getUniqueId());
                for (String line : getConfig().getStringList("punishment.broadcast")) {
                    Bukkit.broadcast(color(line
                            .replace("%player%", player.getName())
                            .replace("%check%", checkName)));
                }
                String cmd = getConfig().getString("punishment.ban-command", "tempban %player% 3d 1.0 [NOSMIAC]")
                        .replace("%player%", player.getName());
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
            }
        }.runTaskLater(this, 50L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        airStuckTicks.remove(id);
        perfectHits.remove(id);
        lastYaw.remove(id);
        // Если читер ливнул прямо во время анимации казни — все равно баним!
        if (punishing.remove(id)) {
            String cmd = getConfig().getString("punishment.ban-command", "tempban %player% 3d 1.0 [NOSMIAC]")
                    .replace("%player%", event.getPlayer().getName());
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
        }
    }

    private double distanceToBox(Vector point, BoundingBox box) {
        double dx = Math.max(0, Math.max(box.getMinX() - point.getX(), point.getX() - box.getMaxX()));
        double dy = Math.max(0, Math.max(box.getMinY() - point.getY(), point.getY() - box.getMaxY()));
        double dz = Math.max(0, Math.max(box.getMinZ() - point.getZ(), point.getZ() - box.getMaxZ()));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private float wrapAngle(float angle) {
        angle %= 360.0f;
        if (angle >= 180.0f) angle -= 360.0f;
        if (angle < -180.0f) angle += 360.0f;
        return angle;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            sender.sendMessage(color(getConfig().getString("messages.reloaded", "&aReloaded!")));
            return true;
        }
        sender.sendMessage(color("&#FF0055[NosmiAC] &fИспользуйте: &#FFAA00/nosmiac reload"));
        return true;
    }

    private Component color(String text) {
        if (text == null || text.isEmpty()) return Component.empty();
        Matcher matcher = HEX_PATTERN.matcher(text);
        StringBuilder buffer = new StringBuilder();
        while (matcher.find()) {
            String hex = matcher.group(1);
            StringBuilder replacement = new StringBuilder("§x");
            for (char c : hex.toCharArray()) {
                replacement.append('§').append(c);
            }
            matcher.appendReplacement(buffer, replacement.toString());
        }
        matcher.appendTail(buffer);
        return LegacyComponentSerializer.legacySection().deserialize(buffer.toString().replace('&', '§'));
    }
}
