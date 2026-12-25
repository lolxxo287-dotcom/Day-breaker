package me.daybreaker;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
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
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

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
                || mob instanceof Vex || mob instanceof Parrot || mob instanceof Wither || mob instanceof EnderDragon) {
            p.setAllowFlight(true);
        }
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            if (!viewer.equals(p)) viewer.hidePlayer(plugin, p);
        }
        p.sendMessage(Component.text("You are possessing a " + mob.getName() + ". Use /possess to leave.", NamedTextColor.DARK_PURPLE));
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
