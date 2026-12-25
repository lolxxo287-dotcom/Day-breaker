package me.daybreaker;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.util.*;

/** The Day Breaker sword, its recipe, plus /daybreaker, /trust and /untrust. */
public class DayBreakerPlugin extends JavaPlugin implements Listener {

    // ---- Crafting recipe (3x3), made from BlissGems items ----
    // F = Gem Fragment, U = Gem Upgrader, P = Prismatic Edge, E = Energy Bottle
    private static final String[] SHAPE = {"FUF", "FPF", "FEF"};

    // ---- Fire beam (right click) ----
    private static final double BEAM_RANGE = 30.0;
    private static final double BEAM_DAMAGE = 10.0;           // 5 hearts
    private static final int BEAM_FIRE_TICKS = 100;           // 5 seconds
    private static final long BEAM_COOLDOWN_MS = 5000;

    // ---- Healing aura (F) ----
    private static final double AURA_RADIUS = 5.0;
    private static final double AURA_HEAL = 2.0;              // 1 heart per second
    private static final int AURA_DURATION_TICKS = 200;       // 10 seconds
    private static final long AURA_COOLDOWN_MS = 30000;

    // ---- Daybreak slam (shift + right click) ----
    private static final double SLAM_RADIUS = 10.0;
    private static final double SLAM_UP = 1.5;
    private static final double SLAM_DOWN = -3.0;
    private static final int SLAM_AIR_TICKS = 25;             // time before the slam
    private static final double SLAM_DAMAGE = 8.0;            // 4 hearts
    private static final long SLAM_COOLDOWN_MS = 30000;

    private PossessFeature possess;
    private NamespacedKey key;
    private NamespacedKey blissId;
    private File trustFile;
    private YamlConfiguration trust;
    private final Map<UUID, Long> beamCooldowns = new HashMap<>();
    private final Map<UUID, Long> auraCooldowns = new HashMap<>();
    private final Map<UUID, Long> slamCooldowns = new HashMap<>();
    private final Set<UUID> slammed = new HashSet<>();
    private final Set<UUID> auraActive = new HashSet<>();
    private final Map<UUID, Long> hudPause = new HashMap<>();
    private final Set<Entity> displays = new HashSet<>();

    @Override
    public void onEnable() {
        key = new NamespacedKey(this, "day_breaker");
        blissId = new NamespacedKey("blissgems", "item_id"); // how BlissGems tags its items
        trustFile = new File(getDataFolder(), "trusted.yml");
        trust = YamlConfiguration.loadConfiguration(trustFile);
        getServer().getPluginManager().registerEvents(this, this);

        ShapedRecipe recipe = new ShapedRecipe(key, create());
        recipe.shape(SHAPE);
        recipe.setIngredient('F', Material.PRISMARINE_SHARD);
        recipe.setIngredient('U', Material.ENCHANTED_BOOK);
        recipe.setIngredient('P', Material.NETHERITE_SWORD);
        recipe.setIngredient('E', Material.GHAST_TEAR);
        getServer().addRecipe(recipe);
        possess = new PossessFeature(this);
        getServer().getScheduler().runTaskTimer(this, this::updateHud, 5L, 5L);
    }

    @Override
    public void onDisable() {
        if (possess != null) possess.shutdown();
        displays.forEach(Entity::remove);
        displays.clear();
        getServer().removeRecipe(key);
    }

    // ---------------- Recipe ----------------

    // The recipe above only checks materials, so make sure they are the real BlissGems items
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPrepareCraft(PrepareItemCraftEvent event) {
        if (!(event.getRecipe() instanceof Keyed recipe) || !recipe.getKey().equals(key)) return;
        ItemStack[] grid = event.getInventory().getMatrix();
        String pattern = String.join("", SHAPE);
        for (int i = 0; i < pattern.length(); i++) {
            String needed = switch (pattern.charAt(i)) {
                case 'F' -> "gem_fragment";
                case 'U' -> "gem_upgrader";
                case 'P' -> "prismatic_edge";
                default -> "energy_bottle";
            };
            if (grid.length != 9 || !needed.equals(blissItem(grid[i]))) {
                event.getInventory().setResult(null);
                return;
            }
        }
    }

    // The auto Crafter block skips the check above, so it may not make Day Breaker
    @EventHandler
    public void onCrafter(CrafterCraftEvent event) {
        if (event.getRecipe().getKey().equals(key)) event.setCancelled(true);
    }

    private String blissItem(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(blissId, PersistentDataType.STRING);
    }

    // ---------------- Item ----------------

    public ItemStack create() {
        ItemStack sword = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = sword.getItemMeta();
        meta.displayName(Component.text("Day Breaker", NamedTextColor.GOLD)
                .decoration(TextDecoration.BOLD, true)
                .decoration(TextDecoration.UNDERLINED, true)
                .decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                lore("&7A blade that carries the first light of dawn."),
                lore(""),
                lore("&6Right Click &7to fire a &cfire beam"),
                lore("&7that sets whoever it strikes ablaze."),
                lore(""),
                lore("&6Press F &7to raise a &ehealing aura"),
                lore("&7for you and the players you /trust."),
                lore(""),
                lore("&6Sneak + Right Click &7to launch nearby"),
                lore("&7players skyward and &cslam them down.")));
        meta.setItemModel(new NamespacedKey("daybreaker", "day_breaker")); // 3D model from the resource pack
        meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        sword.setItemMeta(meta);
        return sword;
    }

    private Component lore(String text) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(text)
                .decoration(TextDecoration.ITALIC, false);
    }

    // ---------------- Cooldown bar ----------------

    private static final Key ICONS = Key.key("daybreaker", "icons");

    private void updateHud() {
        long now = System.currentTimeMillis();
        for (Player p : getServer().getOnlinePlayers()) {
            if (!isDayBreaker(p.getInventory().getItemInMainHand())) continue;
            UUID id = p.getUniqueId();
            if (hudPause.getOrDefault(id, 0L) > now) continue;
            Component aura = auraActive.contains(id)
                    ? Component.text("Active", NamedTextColor.YELLOW)
                    : status(auraCooldowns.get(id), AURA_COOLDOWN_MS, now);
            p.sendActionBar(Component.empty()
                    .append(icon("\uE001")).append(Component.space())
                    .append(status(beamCooldowns.get(id), BEAM_COOLDOWN_MS, now))
                    .append(Component.text("   "))
                    .append(icon("\uE002")).append(Component.space())
                    .append(aura)
                    .append(Component.text("   "))
                    .append(icon("\uE003")).append(Component.space())
                    .append(status(slamCooldowns.get(id), SLAM_COOLDOWN_MS, now)));
        }
    }

    private Component icon(String glyph) {
        return Component.text(glyph, NamedTextColor.WHITE).font(ICONS);
    }

    private Component status(Long last, long cooldown, long now) {
        long left = last == null ? 0 : cooldown - (now - last);
        return left <= 0
                ? Component.text("Ready!", NamedTextColor.GREEN)
                : Component.text((long) Math.ceil(left / 1000.0) + "s", NamedTextColor.RED);
    }

    public boolean isDayBreaker(ItemStack item) {
        if (item == null || item.getType() != Material.NETHERITE_SWORD || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(key, PersistentDataType.BYTE);
    }

    // ---------------- Controls ----------------

    @EventHandler
    public void onClick(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = event.getPlayer();
        if (!isDayBreaker(p.getInventory().getItemInMainHand())) return;
        if (p.isSneaking()) slam(p);
        else beam(p);
    }

    @EventHandler
    public void onSwap(PlayerSwapHandItemsEvent event) {
        Player p = event.getPlayer();
        if (!isDayBreaker(p.getInventory().getItemInMainHand())) return;
        event.setCancelled(true);
        aura(p);
    }

    private boolean ready(Player p, Map<UUID, Long> map, long cooldown) {
        long now = System.currentTimeMillis();
        Long last = map.get(p.getUniqueId());
        if (last != null && now - last < cooldown) {
            return false;
        }
        map.put(p.getUniqueId(), now);
        return true;
    }

    // ---------------- Fire beam ----------------

    private void beam(Player p) {
        if (!ready(p, beamCooldowns, BEAM_COOLDOWN_MS)) return;
        World world = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();

        double length = BEAM_RANGE;
        RayTraceResult wall = world.rayTraceBlocks(eye, dir, BEAM_RANGE, FluidCollisionMode.NEVER, true);
        if (wall != null) length = wall.getHitPosition().distance(eye.toVector());

        // Block models: a bright core inside an orange glass shell, both thinning out as the beam fades
        Location start = eye.clone().add(dir.clone().multiply(1.2)).subtract(0, 0.25, 0);
        start.setDirection(dir);
        float visible = (float) Math.max(0.1, length - 1.2);
        fadingBeam(start, Material.SHROOMLIGHT, 0.22f, visible);
        fadingBeam(start, Material.ORANGE_STAINED_GLASS, 0.5f, visible);

        // Twin spirals around the beam, with a sun ring every 5 blocks
        Vector side = dir.getCrossProduct(Math.abs(dir.getY()) > 0.95 ? new Vector(1, 0, 0) : new Vector(0, 1, 0)).normalize();
        Vector up = side.getCrossProduct(dir).normalize();
        for (double d = 1.5; d <= length; d += 0.25) {
            Location point = eye.clone().add(dir.clone().multiply(d));
            for (int strand = 0; strand < 2; strand++) {
                double angle = d * 2.2 + strand * Math.PI;
                Vector out = side.clone().multiply(Math.cos(angle) * 0.6).add(up.clone().multiply(Math.sin(angle) * 0.6));
                world.spawnParticle(Particle.DUST, point.clone().add(out), 1,
                        new Particle.DustOptions(strand == 0 ? Color.ORANGE : Color.YELLOW, 1.1f));
            }
            if (d % 5 == 0) {
                for (int i = 0; i < 24; i++) {
                    double angle = i * Math.PI / 12;
                    Vector out = side.clone().multiply(Math.cos(angle)).add(up.clone().multiply(Math.sin(angle)));
                    world.spawnParticle(Particle.FLAME, point, 0, out.getX(), out.getY(), out.getZ(), 0.09);
                }
            }
        }
        Location impact = eye.clone().add(dir.clone().multiply(length));
        world.spawnParticle(Particle.LAVA, impact, 20, 0.3, 0.3, 0.3, 0);
        world.spawnParticle(Particle.FLAME, impact, 50, 0.1, 0.1, 0.1, 0.18);
        world.spawnParticle(Particle.EXPLOSION, impact, 1);
        world.playSound(impact, Sound.ENTITY_GENERIC_EXPLODE, 0.7f, 1.6f);

        Set<Entity> hit = new HashSet<>();
        for (double d = 0.5; d <= length; d += 0.5) {
            Location point = eye.clone().add(dir.clone().multiply(d));
            for (Entity e : world.getNearbyEntities(point, 0.7, 0.7, 0.7)) {
                if (!(e instanceof LivingEntity target) || e instanceof ArmorStand) continue;
                if (e.equals(p) || !hit.add(e)) continue;
                if (e instanceof Player other && isTrusted(p, other)) continue;
                target.setFireTicks(BEAM_FIRE_TICKS);
                target.damage(BEAM_DAMAGE, p);
            }
        }
        world.playSound(eye, Sound.ENTITY_BLAZE_SHOOT, 1.2f, 0.7f);
    }

    // ---------------- Healing aura ----------------

    private void aura(Player p) {
        if (!ready(p, auraCooldowns, AURA_COOLDOWN_MS)) return;

        List<BlockDisplay> orbs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            orbs.add(block(flat(p.getLocation()), i % 2 == 0 ? Material.GOLD_BLOCK : Material.SHROOMLIGHT,
                    new Vector3f(-0.12f, -0.3f, -0.12f), new Vector3f(0.24f, 0.6f, 0.24f)));
        }
        // A small spinning sun above the holder's head
        List<BlockDisplay> sun = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            sun.add(block(flat(p.getLocation()), Material.GLOWSTONE,
                    new Vector3f(-0.25f, -0.04f, -0.25f), new Vector3f(0.5f, 0.08f, 0.5f)));
        }
        p.getWorld().playSound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 1.0f, 1.4f);
        auraActive.add(p.getUniqueId());

        new BukkitRunnable() {
            int ticks = 0;

            @Override
            public void run() {
                if (!p.isOnline() || p.isDead() || ticks >= AURA_DURATION_TICKS
                        || !isDayBreaker(p.getInventory().getItemInMainHand())) {
                    orbs.forEach(DayBreakerPlugin.this::remove);
                    sun.forEach(DayBreakerPlugin.this::remove);
                    auraActive.remove(p.getUniqueId());
                    cancel();
                    return;
                }
                Location center = p.getLocation();
                World world = center.getWorld();
                for (int i = 0; i < orbs.size(); i++) {
                    double angle = ticks * 0.08 + i * Math.PI / 3;
                    orbs.get(i).teleport(flat(center).add(Math.cos(angle) * 1.6,
                            1.0 + Math.sin(ticks * 0.1 + i) * 0.35, Math.sin(angle) * 1.6));
                }
                for (int i = 0; i < sun.size(); i++) {
                    Location above = flat(center).add(0, 2.6, 0);
                    above.setYaw(ticks * 6 + i * 45);
                    sun.get(i).teleport(above);
                }
                // Outer ring and eight turning sun rays on the ground
                for (int i = 0; i < 48; i++) {
                    double angle = i * Math.PI / 24;
                    world.spawnParticle(Particle.DUST,
                            center.clone().add(Math.cos(angle) * AURA_RADIUS, 0.15, Math.sin(angle) * AURA_RADIUS),
                            1, new Particle.DustOptions(Color.fromRGB(255, 190, 40), 1.2f));
                }
                if (ticks % 4 == 0) {
                    for (int ray = 0; ray < 8; ray++) {
                        double angle = ticks * 0.03 + ray * Math.PI / 4;
                        for (double r = 1.0; r <= (ray % 2 == 0 ? 4.0 : 2.8); r += 0.4) {
                            world.spawnParticle(Particle.DUST,
                                    center.clone().add(Math.cos(angle) * r, 0.15, Math.sin(angle) * r),
                                    1, new Particle.DustOptions(Color.YELLOW, 0.9f));
                        }
                    }
                }
                double rise = (ticks % 30) / 30.0 * 2.2;
                for (int i = 0; i < 2; i++) {
                    double angle = ticks * 0.25 + i * Math.PI;
                    world.spawnParticle(Particle.END_ROD,
                            center.clone().add(Math.cos(angle) * 0.8, rise, Math.sin(angle) * 0.8), 1, 0, 0, 0, 0);
                }
                if (ticks % 20 == 0) {
                    for (Player other : world.getPlayers()) {
                        if (other.isDead() || other.getLocation().distanceSquared(center) > AURA_RADIUS * AURA_RADIUS) continue;
                        if (other.equals(p)) {
                            heal(other);
                        } else if (isTrusted(p, other)) {
                            heal(other);
                            // A thread of light from the holder to the friend being healed
                            Location from = center.clone().add(0, 1, 0);
                            Vector step = other.getLocation().add(0, 1, 0).toVector().subtract(from.toVector()).multiply(0.08);
                            for (int i = 0; i < 12; i++) {
                                world.spawnParticle(Particle.WAX_ON, from.add(step), 1, 0, 0, 0, 0);
                            }
                        }
                    }
                }
                ticks += 2;
            }
        }.runTaskTimer(DayBreakerPlugin.this, 0L, 2L);
    }

    private void heal(Player p) {
        AttributeInstance max = p.getAttribute(Attribute.MAX_HEALTH);
        double limit = max != null ? max.getValue() : 20.0;
        if (p.getHealth() >= limit) return;
        p.setHealth(Math.min(limit, p.getHealth() + AURA_HEAL));
        p.getWorld().spawnParticle(Particle.HEART, p.getLocation().add(0, 2.1, 0), 2, 0.3, 0.1, 0.3, 0);
    }

    // ---------------- Daybreak slam ----------------

    private void slam(Player p) {
        List<Player> targets = new ArrayList<>();
        for (Player other : p.getWorld().getPlayers()) {
            if (other.equals(p) || other.isDead() || isTrusted(p, other)) continue;
            if (other.getGameMode() == GameMode.CREATIVE || other.getGameMode() == GameMode.SPECTATOR) continue;
            if (other.getLocation().distanceSquared(p.getLocation()) <= SLAM_RADIUS * SLAM_RADIUS) targets.add(other);
        }
        if (targets.isEmpty()) {
            hudPause.put(p.getUniqueId(), System.currentTimeMillis() + 1500);
            p.sendActionBar(Component.text("No one nearby to slam.", NamedTextColor.GRAY));
            return;
        }
        if (!ready(p, slamCooldowns, SLAM_COOLDOWN_MS)) return;
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_BLAZE_SHOOT, 1.5f, 0.5f);
        shockwave(p.getLocation(), SLAM_RADIUS);
        targets.forEach(target -> launchAndSlam(p, target));
    }

    private void launchAndSlam(Player caster, Player target) {
        UUID id = target.getUniqueId();
        slammed.add(id); // we deal the slam damage ourselves, so normal fall damage is cancelled
        target.setVelocity(new Vector(0, SLAM_UP, 0));

        new BukkitRunnable() {
            int ticks = 0;

            @Override
            public void run() {
                ticks++;
                if (!target.isOnline() || target.isDead()) {
                    slammed.remove(id);
                    cancel();
                    return;
                }
                if (ticks < SLAM_AIR_TICKS) {
                    for (int i = 0; i < 3; i++) {
                        double angle = ticks * 0.5 + i * Math.PI * 2 / 3;
                        target.getWorld().spawnParticle(Particle.FLAME,
                                target.getLocation().add(Math.cos(angle), 0.5, Math.sin(angle)), 2, 0.05, 0.05, 0.05, 0);
                    }
                } else if (ticks == SLAM_AIR_TICKS) {
                    target.setVelocity(new Vector(0, SLAM_DOWN, 0));
                } else if (!target.isOnGround() && ticks <= SLAM_AIR_TICKS + 60) {
                    // A streak of fire behind the falling player
                    target.getWorld().spawnParticle(Particle.FLAME, target.getLocation().add(0, 2, 0), 20, 0.15, 1.0, 0.15, 0.01);
                } else {
                    Location loc = target.getLocation();
                    shockwave(loc, 4.0);
                    BlockDisplay pillar = block(flat(loc), Material.ORANGE_STAINED_GLASS,
                            new Vector3f(-0.6f, 0, -0.6f), new Vector3f(1.2f, 8f, 1.2f));
                    BlockDisplay core = block(flat(loc), Material.SHROOMLIGHT,
                            new Vector3f(-0.2f, 0, -0.2f), new Vector3f(0.4f, 8f, 0.4f));
                    getServer().getScheduler().runTaskLater(DayBreakerPlugin.this, () -> {
                        remove(pillar);
                        remove(core);
                    }, 12L);
                    loc.getWorld().spawnParticle(Particle.BLOCK, loc, 80, 1.2, 0.2, 1.2, Material.MAGMA_BLOCK.createBlockData());
                    loc.getWorld().spawnParticle(Particle.EXPLOSION, loc, 3, 0.6, 0.1, 0.6, 0);
                    loc.getWorld().spawnParticle(Particle.LAVA, loc, 25, 1.0, 0.2, 1.0, 0);
                    loc.getWorld().playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 0.8f);
                    target.setFallDistance(0f);
                    target.damage(SLAM_DAMAGE, caster);
                    getServer().getScheduler().runTaskLater(DayBreakerPlugin.this, () -> slammed.remove(id), 5L);
                    cancel();
                }
            }
        }.runTaskTimer(DayBreakerPlugin.this, 1L, 1L);
    }

    @EventHandler
    public void onFall(EntityDamageEvent event) {
        if (event.getCause() == EntityDamageEvent.DamageCause.FALL
                && slammed.contains(event.getEntity().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    // ---------------- Effects ----------------

    // A ring of fire that spreads outward along the ground
    private void shockwave(Location center, double radius) {
        Location origin = center.clone().add(0, 0.2, 0);
        new BukkitRunnable() {
            double r = 0.5;

            @Override
            public void run() {
                if (r > radius) {
                    cancel();
                    return;
                }
                int points = (int) (r * 12);
                for (int i = 0; i < points; i++) {
                    double angle = i * Math.PI * 2 / points;
                    origin.getWorld().spawnParticle(Particle.FLAME,
                            origin.clone().add(Math.cos(angle) * r, 0, Math.sin(angle) * r), 1, 0, 0.05, 0, 0);
                }
                r += 1.0;
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    private void fadingBeam(Location start, Material material, float width, float length) {
        BlockDisplay display = block(start, material,
                new Vector3f(-width / 2, -width / 2, 0), new Vector3f(width, width, length));
        getServer().getScheduler().runTaskLater(this, () -> {
            display.setInterpolationDelay(0);
            display.setInterpolationDuration(8);
            display.setTransformation(new Transformation(new Vector3f(0, 0, 0), new Quaternionf(),
                    new Vector3f(0.01f, 0.01f, length), new Quaternionf()));
        }, 3L);
        getServer().getScheduler().runTaskLater(this, () -> remove(display), 12L);
    }

    // ---------------- Block models ----------------

    private BlockDisplay block(Location at, Material material, Vector3f offset, Vector3f scale) {
        BlockDisplay display = at.getWorld().spawn(at, BlockDisplay.class, d -> {
            d.setBlock(material.createBlockData());
            d.setPersistent(false);
            d.setBrightness(new Display.Brightness(15, 15));
            d.setTeleportDuration(2);
            d.setTransformation(new Transformation(offset, new Quaternionf(), scale, new Quaternionf()));
        });
        displays.add(display);
        return display;
    }

    private void remove(Entity e) {
        e.remove();
        displays.remove(e);
    }

    private Location flat(Location loc) {
        Location copy = loc.clone();
        copy.setYaw(0);
        copy.setPitch(0);
        return copy;
    }

    // ---------------- Trust and commands ----------------

    private boolean isTrusted(Player owner, Player other) {
        return trust.getStringList(owner.getUniqueId().toString()).contains(other.getUniqueId().toString());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Only players can use this command.");
            return true;
        }
        if (cmd.getName().equalsIgnoreCase("daybreaker")) {
            p.getInventory().addItem(create()).values()
                    .forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
            p.sendMessage(Component.text("You have received Day Breaker.", NamedTextColor.GOLD));
            return true;
        }
        if (args.length != 1) return false;

        OfflinePlayer other = getServer().getPlayerExact(args[0]);
        if (other == null) other = getServer().getOfflinePlayerIfCached(args[0]);
        if (other == null) {
            p.sendMessage(Component.text("Player not found: " + args[0], NamedTextColor.RED));
            return true;
        }
        if (other.getUniqueId().equals(p.getUniqueId())) {
            p.sendMessage(Component.text("You are always trusted by your own sword.", NamedTextColor.GRAY));
            return true;
        }

        boolean add = cmd.getName().equalsIgnoreCase("trust");
        String path = p.getUniqueId().toString();
        List<String> list = new ArrayList<>(trust.getStringList(path));
        list.remove(other.getUniqueId().toString());
        if (add) list.add(other.getUniqueId().toString());
        trust.set(path, list);
        try {
            trust.save(trustFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save trusted.yml: " + ex.getMessage());
        }
        p.sendMessage(Component.text((add ? "You now trust " : "You no longer trust ") + args[0] + ".",
                NamedTextColor.GREEN));
        return true;
    }
}
