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
    private final Map<UUID, Integer> aimStreak = new ConcurrentHashMap<>();
    private final Map<UUID, Float> lastYaw = new ConcurrentHashMap<>();
    private final Map<UUID, Double> lastDeltaYaw = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> lastTarget = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastHitTime = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Location>> locationHistory = new ConcurrentHashMap<>();
    private final Set<UUID> punishing = ConcurrentHashMap.newKeySet();

    private static final Pattern HEX_PATTERN = Pattern.compile("&#([A-Fa-f0-9]{6})");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(this, this);

        // Запись истории позиций игроков для детекта Backtrack
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                Deque<Location> history = locationHistory.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
                history.addLast(p.getLocation().clone());
                if (history.size() > 20) history.removeFirst();
            }
        }, 1L, 1L);

        getLogger().info("NosmiAC v2.0 (Aggressive Mode) запущен!");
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
        BoundingBox box = target.getBoundingBox().expand(0.12);
        long now = System.currentTimeMillis();

        // 1. REACH (> 3.5 блоков) — жестко режем любой дальний удар
        if (getConfig().getBoolean("checks.reach.enabled", true)) {
            double maxDist = getConfig().getDouble("checks.reach.max-distance", 3.55);
            double dist = distanceToBox(eye.toVector(), box);
            if (dist > maxDist) {
                event.setCancelled(true);
                flag(attacker, "Reach", String.format(Locale.US, "%.2f блоков", dist),
                        getConfig().getInt("checks.reach.max-vl", 4));
                return;
            }
        }

        // 2. WALLHIT (Удары через стены)
        if (getConfig().getBoolean("checks.wallhit.enabled", true)) {
            Vector targetCenter = box.getCenter();
            Vector dir = targetCenter.clone().subtract(eye.toVector());
            double len = dir.length();
            if (len > 0.3) {
                RayTraceResult blockHit = attacker.getWorld().rayTraceBlocks(
                        eye, dir.normalize(), len - 0.15, FluidCollisionMode.NEVER, true
                );
                if (blockHit != null && blockHit.getHitBlock() != null && blockHit.getHitBlock().getType().isSolid()) {
                    event.setCancelled(true);
                    flag(attacker, "WallHit", "через " + blockHit.getHitBlock().getType().name(),
                            getConfig().getInt("checks.wallhit.max-vl", 3));
                    return;
                }
            }
        }

        // 3. BACKTRACK (Удар по старой позиции при заморозке пакетов)
        if (getConfig().getBoolean("checks.backtrack.enabled", true) && target instanceof Player targetPlayer) {
            Deque<Location> history = locationHistory.get(targetPlayer.getUniqueId());
            if (history != null && !history.isEmpty()) {
                Location oldest = history.peekFirst();
                double currentDist = eye.distance(targetPlayer.getLocation().add(0, 1.0, 0));
                double oldDist = eye.distance(oldest.clone().add(0, 1.0, 0));
                double maxHist = getConfig().getDouble("checks.backtrack.max-history-dist", 4.1);

                // Если текущая дистанция слишком велика или цель резко телепортировалась от точки удара
                if (currentDist > maxHist && oldDist < 3.4) {
                    event.setCancelled(true);
                    flag(attacker, "Backtrack", String.format(Locale.US, "сдвиг %.2fm", currentDist - oldDist),
                            getConfig().getInt("checks.backtrack.max-vl", 5));
                    return;
                }
            }
        }

        // 4. KILLAURA & AIMBOT (Угол, MultiAura, Удар во время еды/щита, AimLock)
        if (getConfig().getBoolean("checks.killaura.enabled", true)) {
            int maxAuraVl = getConfig().getInt("checks.killaura.max-vl", 7);

            // Удар во время использования предмета (еда, щит, зелье)
            if (attacker.isHandRaised() || attacker.isBlocking()) {
                event.setCancelled(true);
                flag(attacker, "KillAura", "удар во время еды/щита", maxAuraVl);
                return;
            }

            // MultiAura (смена цели быстрее 150 мс)
            UUID prevTarget = lastTarget.get(attacker.getUniqueId());
            long prevHit = lastHitTime.getOrDefault(attacker.getUniqueId(), 0L);
            long diffMs = now - prevHit;
            long multiLimit = getConfig().getLong("checks.killaura.multiaura-ms", 150);

            if (prevTarget != null && !prevTarget.equals(target.getUniqueId()) && diffMs < multiLimit) {
                event.setCancelled(true);
                flag(attacker, "MultiAura", diffMs + "мс между целями", maxAuraVl);
                return;
            }
            lastTarget.put(attacker.getUniqueId(), target.getUniqueId());
            lastHitTime.put(attacker.getUniqueId(), now);

            // Проверка угла обзора
            Vector toTarget = box.getCenter().subtract(eye.toVector()).normalize();
            Vector lookDir = eye.getDirection().normalize();
            double angle = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, lookDir.dot(toTarget)))));
            double maxAngle = getConfig().getDouble("checks.killaura.max-angle", 60.0);

            if (angle > maxAngle) {
                event.setCancelled(true);
                flag(attacker, "KillAura", "угол " + (int) angle + "°", maxAuraVl);
                return;
            }

            // Жесткая проверка AimLock (идеальная наводка без человеческого дрожания)
            float prevYaw = lastYaw.getOrDefault(attacker.getUniqueId(), eye.getYaw());
            double deltaYaw = Math.abs(wrapAngle(eye.getYaw() - prevYaw));
            double prevDelta = lastDeltaYaw.getOrDefault(attacker.getUniqueId(), 0.0);
            lastYaw.put(attacker.getUniqueId(), eye.getYaw());
            lastDeltaYaw.put(attacker.getUniqueId(), deltaYaw);

            // Резкий рывок перед ударом или слишком точное ведение цели в движении
            if (angle < 9.0 && (Math.abs(deltaYaw - prevDelta) > 45.0 || deltaYaw > 2.5)) {
                int streak = aimStreak.getOrDefault(attacker.getUniqueId(), 0) + 1;
                aimStreak.put(attacker.getUniqueId(), streak);

                int lockLimit = getConfig().getInt("checks.killaura.aimlock-streak", 5);
                if (streak >= lockLimit) {
                    // Микро-фриз читера при подозрении
                    attacker.setVelocity(new Vector(0, -0.2, 0));
                    attacker.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 15, 3, false, false));
                    flag(attacker, "AimBot", "серия точных наводок x" + streak, maxAuraVl);
                }
            } else {
                aimStreak.put(attacker.getUniqueId(), Math.max(0, aimStreak.getOrDefault(attacker.getUniqueId(), 0) - 1));
            }
        }
    }
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();

        // Блокировка движения по X/Z во время анимации казни HolyWorld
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

        Location from = event.getFrom();
        Location to = event.getTo();
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double horizSpeed = Math.sqrt(dx * dx + dz * dz);

        // 5. NOSLOW (Быстрый бег во время еды, питья зелий, щита или натяжения лука)
        if (getConfig().getBoolean("checks.noslow.enabled", true)) {
            if (player.isHandRaised() || player.isBlocking()) {
                boolean onGround = player.getLocation().clone().subtract(0, 0.2, 0).getBlock().getType().isSolid();
                double maxUseSpeed = getConfig().getDouble("checks.noslow.max-speed-while-using", 0.16);
                if (player.hasPotionEffect(PotionEffectType.SPEED)) {
                    int amp = player.getPotionEffect(PotionEffectType.SPEED).getAmplifier() + 1;
                    maxUseSpeed += amp * 0.045;
                }

                if (onGround && !player.isFlying() && !player.isGliding() && horizSpeed > maxUseSpeed) {
                    event.setTo(from);
                    flag(player, "NoSlow", String.format(Locale.US, "скорость %.2f при юзе", horizSpeed),
                            getConfig().getInt("checks.noslow.max-vl", 5));
                    return;
                }
            }
        }

        // 6. AIR STUCK (Зависание в воздухе без движения по Y)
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
                double dy = Math.abs(to.getY() - from.getY());
                if (dy < 0.0005) {
                    int ticks = airStuckTicks.getOrDefault(player.getUniqueId(), 0) + 1;
                    airStuckTicks.put(player.getUniqueId(), ticks);

                    int maxTicks = getConfig().getInt("checks.airstuck.max-air-ticks", 22);
                    if (ticks >= maxTicks) {
                        airStuckTicks.put(player.getUniqueId(), 0);
                        event.setCancelled(true);
                        flag(player, "AirStuck", ticks + " тиков в воздухе",
                                getConfig().getInt("checks.airstuck.max-vl", 4));
                    }
                } else {
                    airStuckTicks.put(player.getUniqueId(), 0);
                }
            } else {
                airStuckTicks.remove(player.getUniqueId());
            }
        }
    }

    private void flag(Player player, String checkName, String info, int maxVl) {
        if (punishing.contains(player.getUniqueId())) return;

        Map<String, Integer> pVl = violations.computeIfAbsent(player.getUniqueId(), k -> new ConcurrentHashMap<>());
        int current = pVl.getOrDefault(checkName, 0) + 1;
        pVl.put(checkName, current);

        String alert = getConfig().getString("messages.alert", "")
                .replace("%player%", player.getName())
                .replace("%check%", checkName)
                .replace("%info%", info)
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

        player.setVelocity(new Vector(0, 0.25, 0));
        player.addPotionEffect(new PotionEffect(PotionEffectType.LEVITATION, 80, 2, false, false));
        player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 80, 1, false, false));
        player.getWorld().strikeLightningEffect(player.getLocation());
        player.getWorld().playSound(player.getLocation(), Sound.ENTITY_WITHER_SPAWN, 1.0f, 1.0f);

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
        aimStreak.remove(id);
        lastYaw.remove(id);
        lastDeltaYaw.remove(id);
        lastTarget.remove(id);
        lastHitTime.remove(id);
        locationHistory.remove(id);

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
