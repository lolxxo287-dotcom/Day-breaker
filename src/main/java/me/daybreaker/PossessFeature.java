package me.daybreaker;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Objects;

/** /possess, usable only by RyzetheMC: shared inventory and health, seen only by the possessed player. */
public class PossessFeature implements Listener, CommandExecutor {

    private static final String OWNER = "RyzetheMC";
    private static final double LEASH = 12.0; // furthest the possessor can drift from their host

    private final JavaPlugin plugin;
    private final File backupFile;

    private Player ghost;            // RyzetheMC while possessing, otherwise null
    private Player host;             // the possessed player
    private ItemStack[] last;        // inventory both players had at the last sync
    private double lastHealth;
    private Mob mob;                 // the possessed mob, or null when possessing a player
    private boolean mobHadAi;
    private double ownHealth;
    private boolean hadFlight;
    private long abilityReadyAt;

    public PossessFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.backupFile = new File(plugin.getDataFolder(), "possess-backup.yml");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getCommand("possess").setExecutor(this);
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public void shutdown() {
        stop(true);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p) || !p.getName().equalsIgnoreCase(OWNER)) {
            sender.sendMessage(Component.text("You cannot use this command.", NamedTextColor.RED));
            return true;
        }
        if (args.length == 0) {
            if (ghost != null) {
                stop(true);
                return true;
            }
            // No name given: possess the mob being looked at
            if (!(p.getTargetEntity(20) instanceof Mob looked) || looked.isDead() || p.isDead()) {
                p.sendMessage(Component.text("Look at a mob, or use /possess <player>.", NamedTextColor.RED));
                return true;
            }
            startMob(p, looked);
            return true;
        }
        Player target = plugin.getServer().getPlayerExact(args[0]);
        if (target == null || target.equals(p) || target.isDead() || p.isDead()) {
            p.sendMessage(Component.text("You cannot possess that player.", NamedTextColor.RED));
            return true;
        }
        stop(true);
        start(p, target);
        return true;
    }

    private void start(Player p, Player target) {
        p.closeInventory();
        if (!backup(p)) {
            p.sendMessage(Component.text("Could not back up your inventory, so possession was cancelled.", NamedTextColor.RED));
            return;
        }
        ghost = p;
        host = target;
        last = copy(host.getInventory().getContents());
        ghost.getInventory().setContents(copy(last));
        lastHealth = host.getHealth();
        ghost.setHealth(Math.min(lastHealth, max(ghost)));
        ghost.teleport(host.getLocation());
        ghost.setCollidable(false);
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            if (!viewer.equals(ghost) && !viewer.equals(host)) viewer.hidePlayer(plugin, ghost);
        }
        ghost.sendMessage(Component.text("You are possessing " + host.getName() + ". Use /possess to leave.", NamedTextColor.DARK_PURPLE));
        host.sendMessage(Component.text(ghost.getName() + " has possessed you.", NamedTextColor.DARK_PURPLE));
    }

    // ---------------- Mobs ----------------

    // RyzetheMC becomes the mob: it goes where they go and looks where they look
    private void startMob(Player p, Mob target) {
        ghost = p;
        mob = target;
        ownHealth = p.getHealth();
        hadFlight = p.getAllowFlight();
        mobHadAi = mob.hasAI();
        mob.leaveVehicle();
        mob.eject();
        mob.setAI(false);
        mob.setCollidable(false);
        p.teleport(mob.getLocation());
        p.setCollidable(false);
        p.hideEntity(plugin, mob); // otherwise the mob blocks the view and takes your own hits
        if (mob instanceof Flying || mob instanceof Bat || mob instanceof Bee || mob instanceof Allay
                || mob instanceof Vex || mob instanceof Parrot || mob instanceof Wither || mob instanceof EnderDragon
                || mob instanceof Phantom || mob instanceof Blaze) {
            p.setAllowFlight(true);
            p.teleport(p.getLocation().add(0, 0.5, 0));
            p.setFlying(true);
        }
        abilityReadyAt = 0;
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            if (!viewer.equals(p)) viewer.hidePlayer(plugin, p);
        }
        p.sendMessage(Component.text("You are possessing a " + mob.getName() + ". Press F for its ability, /possess to leave.", NamedTextColor.DARK_PURPLE));
    }

    private void tickMob() {
        if (mob.isDead() || !mob.isValid()) {
            stopMob();
            return;
        }
        mob.teleport(ghost.getLocation());
        ghost.setFireTicks(0);
        // Your hearts show how much health the mob has left
        double share = mob.getHealth() / mob.getAttribute(Attribute.MAX_HEALTH).getValue();
        ghost.setHealth(Math.max(1.0, Math.min(1.0, share) * max(ghost)));
    }

    private void stopMob() {
        Player p = ghost;
        Mob old = mob;
        ghost = null;
        mob = null;
        if (old.isValid()) {
            old.setAI(mobHadAi);
            old.setCollidable(true);
        }
        p.showEntity(plugin, old);
        p.setCollidable(true);
        if (p.isFlying() && !hadFlight) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 200, 0));
        }
        p.setAllowFlight(hadFlight);
        p.setFallDistance(0f);
        p.setHealth(Math.max(1.0, Math.min(ownHealth, max(p))));
        for (Player viewer : plugin.getServer().getOnlinePlayers()) viewer.showPlayer(plugin, p);
        p.sendMessage(Component.text("You are no longer possessing anything.", NamedTextColor.GRAY));
    }

    // Attacks hit as hard as the mob would, and you cannot hit your own body
    @EventHandler(ignoreCancelled = true)
    public void onMobAttack(EntityDamageByEntityEvent event) {
        if (mob == null || !event.getDamager().equals(ghost)) return;
        if (event.getEntity().equals(mob)) {
            event.setCancelled(true);
            return;
        }
        AttributeInstance attack = mob.getAttribute(Attribute.ATTACK_DAMAGE);
        event.setDamage(attack == null ? 1.0 : attack.getValue());
    }

    // ---------------- Mob abilities (F, or Sneak + F) ----------------

    @EventHandler(priority = EventPriority.LOWEST)
    public void onAbilityKey(PlayerSwapHandItemsEvent event) {
        if (mob == null || !event.getPlayer().equals(ghost)) return;
        event.setCancelled(true);
        long now = System.currentTimeMillis();
        if (now < abilityReadyAt) {
            ghost.sendActionBar(Component.text("Ability ready in " + ((abilityReadyAt - now) / 1000 + 1) + "s", NamedTextColor.RED));
            return;
        }
        int seconds = useAbility(ghost.isSneaking());
        if (seconds == 0) {
            ghost.sendActionBar(Component.text("Nothing happens (no ability, or no target).", NamedTextColor.GRAY));
        }
        abilityReadyAt = now + seconds * 1000L;
    }

    /** Uses the mob's ability and returns its cooldown in seconds, or 0 if nothing happened. */
    private int useAbility(boolean sneaking) {
        World world = ghost.getWorld();
        Location eye = ghost.getEyeLocation();
        Vector dir = eye.getDirection();

        if (mob instanceof Blaze) {
            for (int i = 0; i < 3; i++) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    if (mob instanceof Blaze) ghost.launchProjectile(SmallFireball.class);
                }, i * 5L);
            }
            return 3;
        }
        if (mob instanceof Ghast) { ghost.launchProjectile(LargeFireball.class); return 3; }
        if (mob instanceof EnderDragon) { ghost.launchProjectile(DragonFireball.class); return 4; }
        if (mob instanceof Wither) { ghost.launchProjectile(WitherSkull.class).setCharged(sneaking); return 2; }
        if (mob instanceof Breeze) { ghost.launchProjectile(BreezeWindCharge.class); return 2; }
        if (mob instanceof Snowman) { ghost.launchProjectile(Snowball.class); return 1; }
        if (mob instanceof Llama) { ghost.launchProjectile(LlamaSpit.class); return 2; }
        if (mob instanceof Drowned) {
            ghost.launchProjectile(Trident.class).setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
            return 3;
        }
        if (mob instanceof AbstractSkeleton || mob instanceof Pillager) {
            ghost.launchProjectile(Arrow.class, dir.clone().multiply(2.5)).setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
            return 1;
        }
        if (mob instanceof Witch) {
            ItemStack potion = new ItemStack(Material.SPLASH_POTION);
            PotionMeta meta = (PotionMeta) potion.getItemMeta();
            meta.setBasePotionType(PotionType.HARMING);
            potion.setItemMeta(meta);
            ghost.launchProjectile(ThrownPotion.class).setItem(potion);
            return 4;
        }
        if (mob instanceof Creeper creeper) { creeper.explode(); return 1; } // the creeper is used up
        if (mob instanceof Enderman) {
            Block block = ghost.getTargetBlockExact(40);
            if (block == null) return 0;
            Location to = block.getLocation().add(0.5, 1, 0.5);
            to.setDirection(dir);
            ghost.teleport(to);
            world.playSound(to, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
            return 2;
        }
        if (mob instanceof Evoker) {
            if (sneaking) {
                for (int i = 0; i < 3; i++) world.spawn(ghost.getLocation().add(i - 1, 1.5, 0), Vex.class);
                return 20;
            }
            Vector flat = dir.clone().setY(0).normalize();
            for (int i = 2; i <= 12; i++) {
                world.spawn(ghost.getLocation().add(flat.clone().multiply(i)), EvokerFangs.class, fangs -> fangs.setOwner(mob));
            }
            return 5;
        }
        if (mob instanceof Warden) {
            for (int i = 1; i <= 20; i++) world.spawnParticle(Particle.SONIC_BOOM, eye.clone().add(dir.clone().multiply(i)), 1);
            world.playSound(eye, Sound.ENTITY_WARDEN_SONIC_BOOM, 2f, 1f);
            LivingEntity target = lookedAt(20);
            if (target != null) target.damage(10.0, mob);
            return 8;
        }
        if (mob instanceof Guardian || mob instanceof Shulker) {
            LivingEntity target = lookedAt(20);
            if (target == null) return 0;
            if (mob instanceof Shulker) {
                ghost.launchProjectile(ShulkerBullet.class).setTarget(target);
            } else {
                double distance = eye.distance(target.getEyeLocation());
                for (double d = 1; d < distance; d += 0.5) {
                    world.spawnParticle(Particle.BUBBLE_POP, eye.clone().add(dir.clone().multiply(d)), 3, 0, 0, 0, 0);
                }
                target.damage(mob instanceof ElderGuardian ? 8.0 : 6.0, mob);
            }
            return 4;
        }
        if (mob instanceof IronGolem || mob instanceof Ravager || mob instanceof Goat) {
            for (Entity e : ghost.getNearbyEntities(5, 3, 5)) {
                if (!(e instanceof LivingEntity target) || e.equals(mob)) continue;
                Vector away = target.getLocation().toVector().subtract(ghost.getLocation().toVector()).setY(0);
                if (away.lengthSquared() > 0.01) away.normalize();
                target.damage(6.0, mob);
                target.setVelocity(away.setY(0.8));
            }
            world.playSound(ghost.getLocation(), Sound.ENTITY_IRON_GOLEM_ATTACK, 1.5f, 0.7f);
            return 6;
        }
        if (mob instanceof Spider || mob instanceof Rabbit || mob instanceof Frog) {
            ghost.setVelocity(dir.clone().multiply(1.2).setY(0.8));
            return 2;
        }
        return 0;
    }

    private LivingEntity lookedAt(double range) {
        Location eye = ghost.getEyeLocation();
        RayTraceResult hit = ghost.getWorld().rayTraceEntities(eye, eye.getDirection(), range, 0.5,
                e -> e instanceof LivingEntity && !e.equals(ghost) && !e.equals(mob));
        return hit == null ? null : (LivingEntity) hit.getHitEntity();
    }

    // Your own shots pass through the body you are wearing
    @EventHandler
    public void onProjectileHit(ProjectileHitEvent event) {
        if (mob != null && mob.equals(event.getHitEntity())) event.setCancelled(true);
    }

    /** Ends the possession. syncFirst is false when the host has died and already dropped their items. */
    private void stop(boolean syncFirst) {
        if (ghost == null) return;
        if (mob != null) {
            stopMob();
            return;
        }
        Player p = ghost;
        Player target = host;

        ItemStack cursor = p.getItemOnCursor();
        p.setItemOnCursor(null);
        if (syncFirst) {
            p.closeInventory();
            syncInventory();
            if (cursor.getType() != Material.AIR) {
                target.getInventory().addItem(cursor).values()
                        .forEach(i -> target.getWorld().dropItemNaturally(target.getLocation(), i));
            }
        }
        ghost = null;
        host = null;
        p.getInventory().clear();
        p.closeInventory();
        restore(p);
        p.setCollidable(true);
        for (Player viewer : plugin.getServer().getOnlinePlayers()) viewer.showPlayer(plugin, p);
        p.sendMessage(Component.text("You are no longer possessing anyone.", NamedTextColor.GRAY));
        target.sendMessage(Component.text("You are no longer possessed.", NamedTextColor.GRAY));
    }

    // ---------------- Sharing ----------------

    private void tick() {
        if (ghost == null) return;
        if (mob != null) {
            tickMob();
            return;
        }
        syncInventory();

        // Add up what each player lost or gained, so damage to either one counts for both
        double health = host.getHealth() + ghost.getHealth() - lastHealth;
        health = Math.min(health, Math.min(max(host), max(ghost)));
        if (health <= 0) {
            killHost();
            return;
        }
        host.setHealth(health);
        ghost.setHealth(health);
        lastHealth = health;

        if (!ghost.getWorld().equals(host.getWorld())
                || ghost.getLocation().distanceSquared(host.getLocation()) > LEASH * LEASH) {
            ghost.teleport(host.getLocation());
        }
    }

    private void syncInventory() {
        ItemStack[] theirs = host.getInventory().getContents();
        ItemStack[] mine = ghost.getInventory().getContents();
        for (int i = 0; i < last.length; i++) {
            if (!Objects.equals(theirs[i], last[i])) {
                last[i] = clone(theirs[i]);
                ghost.getInventory().setItem(i, clone(theirs[i]));
            } else if (!Objects.equals(mine[i], last[i])) {
                last[i] = clone(mine[i]);
                host.getInventory().setItem(i, clone(mine[i]));
            }
        }
    }

    private void killHost() {
        Player target = host;
        stop(true);
        target.setHealth(0);
    }

    // ---------------- Events ----------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (ghost == null || !event.getEntity().equals(ghost)) return;
        if (mob != null) {
            event.setCancelled(true); // the mob takes the hits, not you
            return;
        }
        if (event.getFinalDamage() < ghost.getHealth()) return;
        if (ghost.getInventory().getItemInMainHand().getType() == Material.TOTEM_OF_UNDYING
                || ghost.getInventory().getItemInOffHand().getType() == Material.TOTEM_OF_UNDYING) return;
        event.setCancelled(true); // the hit kills the host instead, so items are never dropped twice
        killHost();
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        if (ghost != null && event.getEntity().equals(host)) stop(false);
    }

    @EventHandler
    public void onTarget(EntityTargetEvent event) {
        if (ghost != null && ghost.equals(event.getTarget())) event.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (ghost != null && (event.getPlayer().equals(ghost) || event.getPlayer().equals(host))) stop(true);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        if (ghost != null) p.hidePlayer(plugin, ghost);
        if (p.getName().equalsIgnoreCase(OWNER) && backupFile.exists()) restore(p); // after a crash
    }

    // ---------------- Backup of RyzetheMC's own items ----------------

    private boolean backup(Player p) {
        YamlConfiguration yml = new YamlConfiguration();
        yml.set("items", java.util.Arrays.asList(p.getInventory().getContents()));
        yml.set("health", p.getHealth());
        try {
            yml.save(backupFile);
            return true;
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save possess backup: " + ex.getMessage());
            return false;
        }
    }

    private void restore(Player p) {
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(backupFile);
        List<?> items = yml.getList("items");
        if (items == null) return;
        p.getInventory().setContents(items.toArray(new ItemStack[0]));
        p.setHealth(Math.max(1.0, Math.min(yml.getDouble("health", 20.0), max(p))));
        p.saveData();
        if (!backupFile.delete()) plugin.getLogger().warning("Could not delete " + backupFile.getName());
    }

    private double max(Player p) {
        return p.getAttribute(Attribute.MAX_HEALTH).getValue();
    }

    private static ItemStack clone(ItemStack item) {
        return item == null ? null : item.clone();
    }

    private static ItemStack[] copy(ItemStack[] items) {
        ItemStack[] out = new ItemStack[items.length];
        for (int i = 0; i < items.length; i++) out[i] = clone(items[i]);
        return out;
    }
}
