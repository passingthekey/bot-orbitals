package me.jskat.homebasebotorbitals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import me.jskat.homebasebotorbitals.event.BotOrbitalEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.entity.Enemy;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;

/**
 * External add-on for Homebase 2.2 that lets bots use orbitals.
 *
 * How it hooks in (all through Homebase's own class loader, no Homebase jar edits):
 *  - finds Homebase's module registry and gets the "bots" (hf) and "unstable" (xq) modules
 *  - reads the bots module's live map of bot objects (UUID -> hf.a), each bot's Mannequin
 *    entity, owner UUID, current combat target (aG) and inventory
 *  - uses the unstable module's own item factory (a(String)) to create real orbital rods
 *    (orbital_strike, stabshot, wither_orbital, creaking_orbital, warden_orbital) and
 *    puts them in every bot's inventory
 *  - when a bot has a living target within range and is off cooldown, consumes one orbital
 *    item and calls the unstable module's own orbital routine at the target's location,
 *    with the bot Mannequin as the explosion/TNT source
 */
public final class BotOrbitalsPlugin
extends JavaPlugin
implements TabCompleter, Listener {
    private static BotOrbitalsPlugin instance;
    private static final Set<String> SUPPORTED = Set.of(
        "orbital_strike", "stabshot", "wither_orbital", "creaking_orbital", "warden_orbital"
    );

    private Plugin homebase;
    private Object botsModule;
    private Object unstableModule;
    private Map<?, ?> botsMap;
    private Class<?> botClass;
    private Field botEntityField;
    private Field botOwnerField;
    private Field botTargetField;
    private Field botInventoryField;
    private Field botNameField;
    private Field botHeldItemField;   // hf.a.kd
    private Field botHeldTicksField;  // hf.a.ke
    private Field botHuntingField;    // hf.a.aI (hunting / war / attack everyone)
    private Field botCommanderCharField; // hf.a.iy (Null commanders X/Y/Z/W)
    private Field botRoleField;       // hf.a.iA (custom kingdom role: 1 general, 2 commander, 3 leader)
    private Method botSyncHandMethod; // hf.g(hf.a) -> syncs held item to Mannequin

    private Method itemFactory;
    private Method strikeNuke;     // orbital_strike: (Player, Location, Entity)
    private Method strikeStab;     // stabshot: (Player, Location)
    private Method strikeWither;   // wither_orbital: (Player, Location)
    private Method strikeMob;      // creaking/warden orbital: (Location, boolean)
    private Method orbitalIdOfItem; // Homebase's static String b(ItemStack)

    private Object savedKitsManager;
    private Method savedKitsState;
    private Method savedKitsSave;
    private Method savedKitsSaveNow;
    private Field savedKitsMap;
    private boolean kitHookAvailable;

    private NamespacedKey orbitalKey;
    private final Map<UUID, Long> botCooldowns = new HashMap<>();
    private final Map<UUID, Integer> botUseCounts = new HashMap<>();
    private final Map<UUID, Integer> lastOrbitalCount = new HashMap<>();
    private final Map<UUID, Integer> engagedSince = new HashMap<>();
    private final Map<UUID, Long> botTopUpTime = new HashMap<>();
    private final Map<UUID, Activation> activations = new HashMap<>();
    private final Map<UUID, PendingGrant> pendingGrants = new HashMap<>();
    private final List<OrbitalEffect> activeEffects = new ArrayList<>();
    private final Map<UUID, KillCredit> killCredits = new HashMap<>();
    private long nextGlobalUseTick;
    private int tickCounter;
    private BukkitTask task;
    private Updater updater;
    private boolean hooked;

    public static BotOrbitalsPlugin getInstance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;
        this.saveDefaultConfig();
        this.reloadConfig();
        this.applyFasterDefaults();
        this.orbitalKey = new NamespacedKey(this, "orbital");
        this.updater = new Updater(this);
        this.updater.reload();
        Bukkit.getPluginManager().registerEvents(this, this);
        if (this.getCommand("botorbitals") != null) {
            this.getCommand("botorbitals").setTabCompleter(this);
        }
        this.homebase = Bukkit.getPluginManager().getPlugin("Homebase");
        if (this.homebase == null || !this.homebase.isEnabled()) {
            this.getLogger().severe("Homebase is not enabled; bot orbitals are off.");
            return;
        }
        try {
            this.bind();
        } catch (Throwable failure) {
            this.getLogger().severe("Couldn't hook Homebase's bots/orbitals modules: " + failure);
            failure.printStackTrace();
            return;
        }
        this.hooked = true;
        this.restartTask();
        if (this.getConfig().getBoolean("kit.auto-add", true)) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                this.ensureOrbitalKit(player);
            }
        }
        this.getLogger().info("Hooked Homebase bots and orbitals (Homebase " + this.homebase.getPluginMeta().getVersion() + "). Bots will use orbitals in fights.");
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (this.hooked && this.getConfig().getBoolean("kit.auto-add", true)) {
            Bukkit.getScheduler().runTask(this, () -> this.ensureOrbitalKit(event.getPlayer()));
        }
    }

    /** Remembers which bot is responsible for orbital explosion damage, so kill messages credit the bot. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onOrbitalDamage(EntityDamageEvent event) {
        if (!this.hooked || this.activeEffects.isEmpty() || event.getDamage() <= 0.0) {
            return;
        }
        EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause != EntityDamageEvent.DamageCause.BLOCK_EXPLOSION && cause != EntityDamageEvent.DamageCause.ENTITY_EXPLOSION) {
            return;
        }
        if (!(event.getEntity() instanceof LivingEntity victim)) {
            return;
        }
        Entity causing = null;
        Entity direct = null;
        try {
            if (event.getDamageSource() != null) {
                causing = event.getDamageSource().getCausingEntity();
                direct = event.getDamageSource().getDirectEntity();
            }
        } catch (Throwable ignored) {
        }
        Location damageLocation = null;
        try {
            if (event.getDamageSource() != null) {
                damageLocation = event.getDamageSource().getDamageLocation();
            }
        } catch (Throwable ignored) {
        }
        if (damageLocation == null) {
            damageLocation = victim.getLocation();
        }

        OrbitalEffect matched = null;
        for (OrbitalEffect effect : this.activeEffects) {
            if (this.tickCounter > effect.expiresTick) {
                continue;
            }
            boolean match = false;
            if (causing != null) {
                if (causing instanceof Player caster && effect.casterId != null && caster.getUniqueId().equals(effect.casterId)) {
                    match = true;
                } else if (causing.getUniqueId().equals(effect.bot.getUniqueId())) {
                    match = true;
                }
            }
            if (!match && direct != null) {
                if (direct instanceof Player caster && effect.casterId != null && caster.getUniqueId().equals(effect.casterId)) {
                    match = true;
                } else if (direct.getUniqueId().equals(effect.bot.getUniqueId())) {
                    match = true;
                }
            }
            if (!match && effect.center != null && damageLocation != null && damageLocation.getWorld() != null && damageLocation.getWorld().equals(effect.center.getWorld())
                && damageLocation.distanceSquared(effect.center) <= effect.radiusSq) {
                match = true;
            }
            if (match) {
                matched = effect;
                break;
            }
        }
        if (matched != null) {
            this.killCredits.put(victim.getUniqueId(), new KillCredit(matched.botName, this.tickCounter));
        }
    }

    /** Overrides the vanilla death message for orbital kills so the bot is credited, not the caster player. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerDeath(PlayerDeathEvent event) {
        KillCredit credit = this.killCredits.remove(event.getEntity().getUniqueId());
        if (credit == null || this.tickCounter - credit.tick > 200) {
            return;
        }
        event.deathMessage(Component.text(event.getEntity().getName() + " was killed by " + credit.botName, NamedTextColor.RED));
    }

    @Override
    public void onDisable() {
        if (this.task != null) {
            this.task.cancel();
            this.task = null;
        }
        if (this.updater != null) {
            this.updater.stop();
        }
        this.botCooldowns.clear();
        this.botUseCounts.clear();
        this.lastOrbitalCount.clear();
        this.engagedSince.clear();
        this.botTopUpTime.clear();
        this.activations.clear();
        this.pendingGrants.clear();
        this.activeEffects.clear();
        this.killCredits.clear();
        this.hooked = false;
        instance = null;
    }

    private static final class OrbitalEffect {
        final UUID casterId;
        final Entity bot;
        final String botName;
        final Location center;
        final double radiusSq;
        final int expiresTick;

        OrbitalEffect(UUID casterId, Entity bot, String botName, Location center, double radiusSq, int expiresTick) {
            this.casterId = casterId;
            this.bot = bot;
            this.botName = botName;
            this.center = center == null ? null : center.clone();
            this.radiusSq = radiusSq;
            this.expiresTick = expiresTick;
        }
    }

    private static final class KillCredit {
        final String botName;
        final int tick;

        KillCredit(String botName, int tick) {
            this.botName = botName;
            this.tick = tick;
        }
    }

    /**
     * Extends Homebase's /bot spawn command: an orbital name (e.g. orbital_strike, nuke,
     * stabshot, wither_orbital, creaking_orbital, warden_orbital, or "orbitals" for all
     * configured ones) can be added anywhere in the arguments. The token is removed before
     * Homebase runs the command, and every bot spawned by that command gets the orbital
     * item put in its inventory.
     *
     * Example: /bot spawn stacked 1 orbital_strike
     *          /bot spawn 3 fighter normal stabshot
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onBotSpawnCommand(PlayerCommandPreprocessEvent event) {
        if (!this.hooked || !this.getConfig().getBoolean("spawn-command-grant", true)) {
            return;
        }
        String message = event.getMessage();
        if (message == null) {
            return;
        }
        String[] parts = message.trim().split("\\s+");
        if (parts.length < 4 || !parts[0].equalsIgnoreCase("/bot") || !parts[1].equalsIgnoreCase("spawn")) {
            return;
        }
        List<String> orbitals = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        kept.add(parts[0]);
        kept.add(parts[1]);
        for (int i = 2; i < parts.length; i++) {
            String token = parts[i].toLowerCase(Locale.ROOT);
            if (token.equals("orbitals") || token.equals("allorbitals") || token.equals("all_orbitals")) {
                orbitals.addAll(this.configuredOrbitals());
            } else if (token.endsWith(":all")) {
                String id = normalizeOrbital(token.substring(0, token.length() - 4));
                if (id != null) {
                    orbitals.add(id);
                } else {
                    kept.add(parts[i]);
                }
            } else {
                String id = normalizeOrbital(token);
                if (id != null) {
                    orbitals.add(id);
                } else {
                    kept.add(parts[i]);
                }
            }
        }
        if (orbitals.isEmpty()) {
            return;
        }
        event.setMessage(String.join(" ", kept));
        Set<UUID> known = new HashSet<>();
        for (Object bot : this.snapshotBots()) {
            Object entity = getField(this.botEntityField, bot);
            if (entity instanceof Entity e) {
                known.add(e.getUniqueId());
            }
        }
        this.pendingGrants.put(event.getPlayer().getUniqueId(), new PendingGrant(event.getPlayer().getUniqueId(), orbitals, known, this.tickCounter + 1200));
    }

    private void processPendingGrants() {
        if (this.pendingGrants.isEmpty()) {
            return;
        }
        List<Object> bots = this.snapshotBots();
        for (PendingGrant grant : new ArrayList<>(this.pendingGrants.values())) {
            for (Object bot : bots) {
                Object entityObj = getField(this.botEntityField, bot);
                if (!(entityObj instanceof Entity entity)) {
                    continue;
                }
                UUID entityId = entity.getUniqueId();
                if (grant.known.contains(entityId)) {
                    continue;
                }
                Object owner = getField(this.botOwnerField, bot);
                if (!(owner instanceof UUID ownerId) || !ownerId.equals(grant.playerId)) {
                    continue;
                }
                grant.known.add(entityId);
                boolean first = true;
                for (String orbitalId : grant.orbitals) {
                    this.giveOrbitalToBot(bot, orbitalId, 1, first);
                    first = false;
                }
                if (this.getConfig().getBoolean("debug", false)) {
                    this.getLogger().info("Gave " + entity.getName() + " " + String.join(", ", grant.orbitals) + " from the spawn command");
                }
            }
            if (this.tickCounter >= grant.expiresTick) {
                this.pendingGrants.remove(grant.playerId);
            }
        }
    }

    private boolean giveOrbitalToBot(Object bot, String orbitalId, int count, boolean replaceExisting) {
        try {
            // Explicit gifts are allowed on any bot: putting an orbital in its inventory
            // is what grants it the ability to fire that orbital.
            Inventory inventory = (Inventory) this.botInventoryField.get(bot);
            if (inventory == null) {
                return false;
            }
            ItemStack template = this.createOrbitalItem(orbitalId);
            if (template == null) {
                return false;
            }
            if (replaceExisting) {
                // Explicitly giving an orbital replaces the bot's normal (wither) orbital / old one
                // and re-enables its use (a freshly gifted orbital is a new ability).
                this.removeAllOrbitals(inventory);
                this.resetBotUseState(bot);
                int allowed = Math.min(Math.max(1, count), this.maxOrbitalsPerBot());
                for (int i = 0; i < allowed; i++) {
                    if (!this.addToInventory(inventory, template.clone())) {
                        break;
                    }
                }
                return true;
            }
            this.enforceOrbitalLimit(bot);
            int capacity = Math.max(0, this.maxOrbitalsPerBot() - this.countAllOrbitals(inventory));
            if (capacity <= 0) {
                return false;
            }
            boolean any = false;
            int allowed = Math.min(Math.max(1, count), capacity);
            for (int i = 0; i < allowed; i++) {
                if (this.addToInventory(inventory, template.clone())) {
                    any = true;
                } else {
                    break;
                }
            }
            return any;
        } catch (Throwable failure) {
            return false;
        }
    }

    private int maxOrbitalsPerBot() {
        return Math.max(1, Math.min(64, this.getConfig().getInt("max-orbitals-per-bot", 1)));
    }

    private int maxUsesPerBot() {
        return Math.max(1, this.getConfig().getInt("max-uses-per-bot", 1));
    }

    private boolean onlyCommanders() {
        return this.getConfig().getBoolean("only-commanders", true);
    }

    /** A freshly gifted orbital is a new ability: clear its previous use count/cooldown. */
    private void resetBotUseState(Object bot) {
        try {
            Object entity = this.botEntityField.get(bot);
            if (entity instanceof Entity e) {
                this.botUseCounts.remove(e.getUniqueId());
                this.botCooldowns.remove(e.getUniqueId());
            }
        } catch (Throwable ignored) {
        }
    }

    /** True for Null's X/Y/Z/W commanders and custom-kingdom Commanders (role 2). */
    private boolean isCommander(Object bot) {
        if (bot == null) {
            return false;
        }
        try {
            if (this.botCommanderCharField != null) {
                char ch = this.botCommanderCharField.getChar(bot);
                if (ch != 0 && ch != '-') {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (this.botRoleField != null) {
                int role = this.botRoleField.getInt(bot);
                if (role == 2) {
                    return true;
                }
                if (this.getConfig().getBoolean("commanders-include-leaders-and-generals", false) && (role == 1 || role == 3)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean isEngagedInFight(Object bot) {
        try {
            Object target = this.botTargetField.get(bot);
            if (target instanceof LivingEntity living && living.isValid() && !living.isDead()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (this.botHuntingField != null) {
                return this.botHuntingField.getBoolean(bot);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void updateEngagement(Object bot, Entity entity) {
        UUID id = entity.getUniqueId();
        if (this.isEngagedInFight(bot)) {
            this.engagedSince.putIfAbsent(id, this.tickCounter);
        } else {
            this.engagedSince.remove(id);
        }
    }

    private boolean engagedLongEnough(Entity entity) {
        int seconds = Math.max(0, this.getConfig().getInt("combat-seconds-before-orbital", 30));
        if (seconds <= 0) {
            return true;
        }
        Integer since = this.engagedSince.get(entity.getUniqueId());
        return since != null && this.tickCounter - since >= seconds * 20;
    }

    private void removeAllOrbitals(Inventory inventory) {
        if (inventory == null) {
            return;
        }
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack != null && this.tagOf(stack) != null) {
                inventory.setItem(slot, null);
            }
        }
    }

    private int countAllOrbitals(Inventory inventory) {
        int total = 0;
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack != null && this.tagOf(stack) != null) {
                total += stack.getAmount();
            }
        }
        return total;
    }

    /** Keeps the total number of orbital items a bot carries at or below max-orbitals-per-bot. */
    private void enforceOrbitalLimit(Object bot) {
        try {
            Inventory inventory = (Inventory) this.botInventoryField.get(bot);
            if (inventory == null) {
                return;
            }
            // Do not strip orbitals from non-commanders: an orbital placed in a bot's
            // inventory by hand (or given explicitly) is kept so the bot can use it.
            int max = this.maxOrbitalsPerBot();
            int total = 0;
            for (int slot = 0; slot < inventory.getSize(); slot++) {
                ItemStack stack = inventory.getItem(slot);
                if (stack == null || this.tagOf(stack) == null) {
                    continue;
                }
                int amount = stack.getAmount();
                if (total + amount <= max) {
                    total += amount;
                    continue;
                }
                int keep = Math.max(0, max - total);
                if (keep <= 0) {
                    inventory.setItem(slot, null);
                } else {
                    stack.setAmount(keep);
                    inventory.setItem(slot, stack);
                }
                total += keep;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Decides whether using an orbital on this target is a good idea:
     *  - not the bot itself or its owner
     *  - target is a real fight target (player, bot or monster), not a passive animal
     *  - target still has enough health/absorption to be worth an orbital
     *  - bot is at a safe distance for this orbital's blast radius
     */
    private boolean isBotTarget(LivingEntity target) {
        if (target == null) {
            return false;
        }
        try {
            if (target.getType().name().contains("MANNEQUIN")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return this.findBotObject(target) != null || target.getClass().getSimpleName().contains("Mannequin");
    }

    private boolean isGoodIdea(Object bot, Entity botEntity, LivingEntity target, String orbitalId, double distance) {
        if (target == null || target.getUniqueId().equals(botEntity.getUniqueId())) {
            return false;
        }
        boolean botTarget = this.isBotTarget(target);
        Object owner = getField(this.botOwnerField, bot);
        if (!botTarget && owner instanceof UUID ownerId && target.getUniqueId().equals(ownerId)) {
            return false;
        }
        if (this.getConfig().getBoolean("good-idea.only-fight-targets", true)) {
            boolean isPlayer = target instanceof Player;
            boolean isMonster = target instanceof Enemy;
            if (!isPlayer && !botTarget && !isMonster) {
                return false;
            }
        }
        double health = target.getHealth() + target.getAbsorptionAmount();
        if (botTarget) {
            // Bot-vs-bot wars and 1v1s: bots are always fair game for orbitals.
            if (!this.getConfig().getBoolean("good-idea.allow-bot-targets", true)) {
                return false;
            }
            double minBotHealth = this.getConfig().getDouble("good-idea.min-target-health-bots", 0.0);
            if (health < minBotHealth) {
                return false;
            }
            double botSafe = this.getConfig().getDouble("good-idea.bot-safe-distance." + orbitalId,
                this.getConfig().getDouble("good-idea.bot-safe-distance.default", 0.0));
            return distance >= botSafe;
        }
        double minHealth = this.getConfig().getDouble("good-idea.min-target-health", 8.0);
        if (health < minHealth) {
            return false;
        }
        double safe = this.getConfig().getDouble("good-idea.safe-distance." + orbitalId,
            this.getConfig().getDouble("good-idea.safe-distance.default", this.getConfig().getDouble("min-target-distance", 5.0)));
        return distance >= safe;
    }

    private static final class PendingGrant {
        final UUID playerId;
        final List<String> orbitals;
        final Set<UUID> known;
        final int expiresTick;

        PendingGrant(UUID playerId, List<String> orbitals, Set<UUID> known, int expiresTick) {
            this.playerId = playerId;
            this.orbitals = new ArrayList<>(orbitals);
            this.known = known;
            this.expiresTick = expiresTick;
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("homebase.admin")) {
            sender.sendMessage(Component.text("You don't have permission to do that.", NamedTextColor.RED));
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            this.reloadConfig();
            this.applyFasterDefaults();
            if (this.updater != null) {
                this.updater.reload();
            }
            this.restartTask();
            sender.sendMessage(Component.text("HomebaseBotOrbitals config reloaded.", NamedTextColor.GREEN));
            return true;
        }
        if (args.length > 0 && (args[0].equalsIgnoreCase("update") || args[0].equalsIgnoreCase("check"))) {
            if (this.updater != null) {
                this.updater.checkNow();
            }
            sender.sendMessage(Component.text("Checking for HomebaseBotOrbitals updates...", NamedTextColor.GRAY));
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("fire")) {
            if (args.length < 3) {
                sender.sendMessage(Component.text("/" + label + " fire <bot|all> <orbital> [targetPlayer]", NamedTextColor.GRAY));
                return true;
            }
            if (!this.hooked) {
                sender.sendMessage(Component.text("Homebase bots/orbitals are not hooked.", NamedTextColor.RED));
                return true;
            }
            String orbitalId = args[2].toLowerCase(Locale.ROOT);
            if (orbitalId.equals("nuke")) {
                orbitalId = "orbital_strike";
            } else if (orbitalId.equals("stab")) {
                orbitalId = "stabshot";
            } else if (orbitalId.equals("wither")) {
                orbitalId = "wither_orbital";
            }
            if (!SUPPORTED.contains(orbitalId)) {
                sender.sendMessage(Component.text("Unknown orbital '" + args[2] + "'. Supported: " + String.join(", ", SUPPORTED), NamedTextColor.RED));
                return true;
            }
            Player forcedTarget = null;
            if (args.length >= 4) {
                forcedTarget = Bukkit.getPlayerExact(args[3]);
                if (forcedTarget == null) {
                    sender.sendMessage(Component.text("Player '" + args[3] + "' isn't online.", NamedTextColor.RED));
                    return true;
                }
            }
            int fired = 0;
            int total = 0;
            for (Object bot : this.snapshotBots()) {
                String name = this.botName(bot);
                if (!args[1].equalsIgnoreCase("all") && !args[1].equalsIgnoreCase("*") && !name.equalsIgnoreCase(args[1])) {
                    continue;
                }
                Object entityObj = this.getField(this.botEntityField, bot);
                if (!(entityObj instanceof Entity entity)) {
                    continue;
                }
                total++;
                Location location = null;
                LivingEntity target = forcedTarget;
                if (target != null) {
                    location = target.getLocation();
                } else {
                    Object currentTarget = this.getField(this.botTargetField, bot);
                    if (currentTarget instanceof LivingEntity living && living.isValid() && !living.isDead()) {
                        target = living;
                        location = living.getLocation();
                    }
                }
                if (location == null) {
                    continue;
                }
                if (this.triggerForcedBot(bot, entity, orbitalId, location, target)) {
                    fired++;
                }
            }
            if (total == 0) {
                sender.sendMessage(Component.text("No Homebase bot matched '" + args[1] + "'. Use /botorbitals list to see bots.", NamedTextColor.RED));
            } else {
                sender.sendMessage(Component.text("Fired " + orbitalId + " from " + fired + " of " + total + " bot(s).", fired > 0 ? NamedTextColor.GREEN : NamedTextColor.GRAY));
            }
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("give")) {
            if (args.length < 3) {
                sender.sendMessage(Component.text("/" + label + " give <bot|all> <orbital> [count]", NamedTextColor.GRAY));
                return true;
            }
            if (!this.hooked) {
                sender.sendMessage(Component.text("Homebase bots/orbitals are not hooked.", NamedTextColor.RED));
                return true;
            }
            String orbitalId = normalizeOrbital(args[2]);
            if (orbitalId == null) {
                sender.sendMessage(Component.text("Unknown orbital '" + args[2] + "'. Supported: " + String.join(", ", SUPPORTED), NamedTextColor.RED));
                return true;
            }
            int count = 1;
            if (args.length >= 4) {
                try {
                    count = Math.max(1, Math.min(64, Integer.parseInt(args[3])));
                } catch (NumberFormatException failure) {
                    sender.sendMessage(Component.text("Count must be a number.", NamedTextColor.RED));
                    return true;
                }
            }
            int gave = 0;
            int total = 0;
            for (Object bot : this.snapshotBots()) {
                String name = this.botName(bot);
                if (!args[1].equalsIgnoreCase("all") && !args[1].equalsIgnoreCase("*") && !name.equalsIgnoreCase(args[1])) {
                    continue;
                }
                total++;
                if (this.giveOrbitalToBot(bot, orbitalId, count, true)) {
                    gave++;
                }
            }
            if (total == 0) {
                sender.sendMessage(Component.text("No Homebase bot matched '" + args[1] + "'.", NamedTextColor.RED));
            } else {
                sender.sendMessage(Component.text("Gave " + orbitalId + " x" + count + " to " + gave + " of " + total + " bot(s).", gave > 0 ? NamedTextColor.GREEN : NamedTextColor.GRAY));
            }
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("kit")) {
            if (!this.hooked || !this.kitHookAvailable) {
                sender.sendMessage(Component.text("Homebase's saved bot kits hook is not available.", NamedTextColor.RED));
                return true;
            }
            Player target = null;
            if (args.length >= 2) {
                target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(Component.text("Player '" + args[1] + "' isn't online.", NamedTextColor.RED));
                    return true;
                }
            } else if (sender instanceof Player self) {
                target = self;
            }
            if (target == null) {
                sender.sendMessage(Component.text("Console: /" + label + " kit <player>", NamedTextColor.GRAY));
                return true;
            }
            String kitName = this.ensureOrbitalKit(target);
            sender.sendMessage(Component.text("Bot kit '" + kitName + "' is ready for " + target.getName() + " (pick it on the Spawn page's kit list).", NamedTextColor.GREEN));
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("list")) {
            List<String> names = new ArrayList<>();
            for (Entity entity : this.getBotEntities()) {
                names.add(entity.getName());
            }
            sender.sendMessage(Component.text("Homebase bots (" + names.size() + "): " + (names.isEmpty() ? "none" : String.join(", ", names)), NamedTextColor.GRAY));
            return true;
        }
        sender.sendMessage(Component.text("/" + label + " <reload|update|fire <bot|all> <orbital> [targetPlayer]|give <bot|all> <orbital> [count]|list|kit [player]>", NamedTextColor.GRAY));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return filterPrefix(List.of("reload", "update", "fire", "list", "kit", "give"), args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            List<String> options = new ArrayList<>();
            options.add("all");
            for (Entity bot : this.getBotEntities()) {
                options.add(bot.getName());
            }
            return filterPrefix(options, args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("give")) {
            return filterPrefix(new ArrayList<>(SUPPORTED), args[2]);
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("give")) {
            return filterPrefix(List.of("1", "2", "3", "5"), args[3]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("kit")) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                names.add(player.getName());
            }
            return filterPrefix(names, args[1]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("fire")) {
            List<String> options = new ArrayList<>();
            options.add("all");
            for (Entity bot : this.getBotEntities()) {
                options.add(bot.getName());
            }
            return filterPrefix(options, args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("fire")) {
            return filterPrefix(new ArrayList<>(SUPPORTED), args[2]);
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("fire")) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                names.add(player.getName());
            }
            return filterPrefix(names, args[3]);
        }
        return List.of();
    }

    private static List<String> filterPrefix(List<String> options, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String option : options) {
            if (option.toLowerCase(Locale.ROOT).startsWith(lower)) {
                result.add(option);
            }
        }
        return result;
    }

    private long globalCooldownTicks() {
        double seconds = this.getConfig().getDouble("global-cooldown-seconds", 40.0);
        if (seconds <= 0.0) {
            seconds = this.getConfig().getLong("global-cooldown-ticks", 800L) / 20.0;
        }
        return Math.max(1L, Math.round(seconds * 20.0));
    }

    /** Upgrades a pre-tuning-v2 config (old defaults) to the faster firing defaults once. */
    private void applyFasterDefaults() {
        try {
            if (!this.getConfig().contains("updates.url")) {
                this.getConfig().set("updates.enabled", true);
                this.getConfig().set("updates.url", Updater.DEFAULT_URL);
                this.getConfig().set("updates.interval-minutes", 10);
                this.getConfig().set("updates.auto-download", true);
                this.getConfig().set("updates.restart-after-download", true);
                this.getConfig().set("updates.restart-delay-seconds", 5);
                this.saveConfig();
            }
            if (!this.getConfig().getBoolean("updates.interval-10", false)) {
                // Older configs checked every 6 hours; check every 10 minutes now.
                if (!this.getConfig().contains("updates.interval-minutes") || this.getConfig().getLong("updates.interval-minutes", 10L) == 360L) {
                    this.getConfig().set("updates.interval-minutes", 10);
                }
                this.getConfig().set("updates.interval-10", true);
                this.saveConfig();
            }
            if (!this.getConfig().contains("global-cooldown-seconds")) {
                this.getConfig().set("global-cooldown-seconds", 40.0);
                this.saveConfig();
            }
            if (!this.getConfig().getBoolean("tuning-v3", false)) {
                if (this.getConfig().getInt("max-orbitals-per-bot", 6) == 6) {
                    this.getConfig().set("max-orbitals-per-bot", 1);
                }
                if (this.getConfig().getInt("uses-per-orbital", 2) == 2) {
                    this.getConfig().set("uses-per-orbital", 1);
                }
                if (this.getConfig().getLong("refill-seconds", 15) == 15) {
                    this.getConfig().set("refill-seconds", 0);
                }
                if (!this.getConfig().contains("max-uses-per-bot")) {
                    this.getConfig().set("max-uses-per-bot", 1);
                }
                this.getConfig().set("tuning-v3", true);
                this.saveConfig();
            }
            if (!this.getConfig().getBoolean("tuning-v4", false)) {
                List<String> orbitals = this.getConfig().getStringList("orbitals");
                if (orbitals.size() == 3 && orbitals.contains("orbital_strike") && orbitals.contains("stabshot") && orbitals.contains("wither_orbital")) {
                    this.getConfig().set("orbitals", List.of("wither_orbital"));
                }
                this.getConfig().set("tuning-v4", true);
                this.saveConfig();
            }
            if (this.getConfig().getBoolean("tuning-v2", false)) {
                return;
            }
            boolean oldDefaults = Math.abs(this.getConfig().getDouble("use-chance", 0.0) - 0.35) < 1.0E-6
                || this.getConfig().getLong("per-bot-cooldown-ticks", 0L) == 160L;
            if (oldDefaults) {
                this.getConfig().set("tuning-v2", true);
                this.getConfig().set("check-interval-ticks", 10);
                this.getConfig().set("use-chance", 0.8);
                this.getConfig().set("per-bot-cooldown-ticks", 60);
                this.getConfig().set("global-cooldown-ticks", 800);
                this.getConfig().set("global-cooldown-seconds", 40.0);
                this.getConfig().set("activate-ticks", 10);
                this.getConfig().set("max-orbitals-per-bot", 6);
                this.getConfig().set("uses-per-orbital", 2);
                this.getConfig().set("refill-seconds", 15);
                this.getConfig().set("orbitals", List.of("orbital_strike", "stabshot", "wither_orbital"));
                if (this.getConfig().getDouble("min-target-distance", 0.0) == 8.0) {
                    this.getConfig().set("min-target-distance", 5.0);
                }
                if (this.getConfig().getDouble("good-idea.min-target-health", 0.0) == 12.0) {
                    this.getConfig().set("good-idea.min-target-health", 8.0);
                }
                if (this.getConfig().getDouble("good-idea.safe-distance.orbital_strike", 0.0) == 18.0) {
                    this.getConfig().set("good-idea.safe-distance.orbital_strike", 12.0);
                }
                if (this.getConfig().getDouble("good-idea.safe-distance.stabshot", 0.0) == 8.0) {
                    this.getConfig().set("good-idea.safe-distance.stabshot", 5.0);
                }
                if (this.getConfig().getDouble("good-idea.safe-distance.wither_orbital", 0.0) == 10.0) {
                    this.getConfig().set("good-idea.safe-distance.wither_orbital", 7.0);
                }
                if (this.getConfig().getDouble("good-idea.safe-distance.creaking_orbital", 0.0) == 12.0) {
                    this.getConfig().set("good-idea.safe-distance.creaking_orbital", 8.0);
                }
                if (this.getConfig().getDouble("good-idea.safe-distance.warden_orbital", 0.0) == 12.0) {
                    this.getConfig().set("good-idea.safe-distance.warden_orbital", 8.0);
                }
                this.saveConfig();
                this.getLogger().info("Applied faster orbital firing defaults (tuning-v2) to config.yml.");
            } else {
                this.getConfig().set("tuning-v2", true);
                this.saveConfig();
            }
        } catch (Throwable ignored) {
        }
    }

    private void restartTask() {
        if (this.task != null) {
            this.task.cancel();
            this.task = null;
        }
        if (!this.isEnabled() || !this.hooked || !this.getConfig().getBoolean("enabled", true)) {
            return;
        }
        long interval = Math.max(1L, this.getConfig().getLong("check-interval-ticks", 10L));
        // Run every tick so an activation can keep the orbital rod held out; scanning happens every check-interval-ticks.
        this.task = Bukkit.getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
    }

    // ------------------------------------------------------------------ hook discovery

    private void bind() throws Exception {
        Class<?> relicClass = this.homebase.getClass();
        Object relicInstance = findRelicInstance(relicClass);
        if (relicInstance == null) {
            throw new IllegalStateException("Homebase plugin instance not found");
        }
        Map<?, ?> modules = findModuleMap(relicClass, relicInstance);
        if (modules == null) {
            throw new IllegalStateException("Homebase module registry not found (is Homebase licensed and running?)");
        }
        this.botsModule = modules.get("bots");
        if (this.botsModule == null) {
            this.botsModule = findModuleById(modules, "bots");
        }
        this.unstableModule = modules.get("unstable");
        if (this.unstableModule == null) {
            this.unstableModule = findModuleById(modules, "unstable");
        }
        if (this.botsModule == null || this.unstableModule == null) {
            throw new IllegalStateException("Homebase modules 'bots' or 'unstable' are not loaded (need the Unstable SMP edition / modules enabled)");
        }

        this.bindBotsModule();
        this.bindOrbitalsModule();
    }

    private void bindBotsModule() throws Exception {
        Class<?> botsClass = this.botsModule.getClass();
        Field mapField = null;
        for (Class<?> c = botsClass; c != null && c != Object.class && mapField == null; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !Map.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                Class<?> valueType = secondTypeArgument(field);
                if (valueType != null && hasFieldOfTypeName(valueType, "Mannequin")) {
                    mapField = field;
                    break;
                }
                if (field.getName().equals("e")) {
                    mapField = field;
                }
            }
        }
        if (mapField == null) {
            throw new IllegalStateException("Bots map field not found");
        }
        mapField.setAccessible(true);
        Object mapValue = mapField.get(this.botsModule);
        if (!(mapValue instanceof Map<?, ?> map)) {
            throw new IllegalStateException("Bots map is not a Map");
        }
        this.botsMap = map;
        Class<?> valueType = secondTypeArgument(mapField);
        if (valueType == null) {
            // map is still empty: find the bot class from the field's generic type failed; fall back to module's nested bot class by Mannequin field
            valueType = findBotClass(botsClass);
        }
        if (valueType == null) {
            throw new IllegalStateException("Bot class not found");
        }
        this.botClass = valueType;
        this.botEntityField = findFieldByTypeName(this.botClass, "Mannequin", "a");
        this.botOwnerField = this.botClass.getDeclaredField("b");
        this.botTargetField = this.botClass.getDeclaredField("aG");
        this.botInventoryField = findInventoryField(this.botClass);
        for (Field field : new Field[]{this.botEntityField, this.botOwnerField, this.botTargetField, this.botInventoryField}) {
            if (field == null) {
                throw new IllegalStateException("A bot field wasn't found in " + this.botClass.getName());
            }
            field.setAccessible(true);
        }
        try {
            this.botNameField = this.botClass.getDeclaredField("o");
            this.botNameField.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            this.botHeldItemField = this.botClass.getDeclaredField("kd");
            this.botHeldItemField.setAccessible(true);
            this.botHeldTicksField = this.botClass.getDeclaredField("ke");
            this.botHeldTicksField.setAccessible(true);
            this.botCommanderCharField = this.botClass.getDeclaredField("iy");
            this.botCommanderCharField.setAccessible(true);
            this.botRoleField = this.botClass.getDeclaredField("iA");
            this.botRoleField.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            this.botHuntingField = this.botClass.getDeclaredField("aI");
            this.botHuntingField.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            this.botSyncHandMethod = botsClass.getDeclaredMethod("g", this.botClass);
            this.botSyncHandMethod.setAccessible(true);
        } catch (Throwable ignored) {
        }
        this.bindSavedKits(botsClass);
    }

    private void bindSavedKits(Class<?> botsClass) {
        try {
            for (Class<?> c = botsClass; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    if (!field.getType().getSimpleName().equals("ht")) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object manager = field.get(this.botsModule);
                    if (manager == null) {
                        continue;
                    }
                    Class<?> htClass = manager.getClass();
                    for (Method method : htClass.getDeclaredMethods()) {
                        Class<?>[] params = method.getParameterTypes();
                        if (params.length == 1 && params[0] == Player.class && method.getReturnType().getSimpleName().equals("ht$a")) {
                            method.setAccessible(true);
                            this.savedKitsState = method;
                        }
                        if (params.length == 0 && method.getReturnType() == void.class) {
                            if (method.getName().equals("a")) {
                                method.setAccessible(true);
                                this.savedKitsSave = method;
                            } else if (method.getName().equals("b")) {
                                method.setAccessible(true);
                                this.savedKitsSaveNow = method;
                            }
                        }
                    }
                    if (this.savedKitsState == null) {
                        continue;
                    }
                    Class<?> stateClass = this.savedKitsState.getReturnType();
                    for (Field stateField : stateClass.getDeclaredFields()) {
                        if (Map.class.isAssignableFrom(stateField.getType()) && secondTypeArgument(stateField) == ItemStack[].class) {
                            stateField.setAccessible(true);
                            this.savedKitsMap = stateField;
                        }
                    }
                    if (this.savedKitsMap != null) {
                        this.savedKitsManager = manager;
                        this.kitHookAvailable = true;
                    }
                    return;
                }
            }
        } catch (Throwable failure) {
            this.getLogger().warning("Saved bot kits hook not available: " + failure);
        }
    }

    private void bindOrbitalsModule() throws Exception {
        Class<?> unstableClass = this.unstableModule.getClass();

        for (Method method : unstableClass.getDeclaredMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (!Modifier.isStatic(method.getModifiers()) && p.length == 1 && p[0] == String.class && method.getReturnType() == ItemStack.class) {
                this.itemFactory = method;
            }
            if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class) {
                continue;
            }
            if (p.length == 3 && p[0] == Player.class && p[1] == Location.class && p[2] == Entity.class) {
                this.strikeNuke = method;
            } else if (p.length == 2 && p[0] == Location.class && p[1] == boolean.class) {
                this.strikeMob = method;
            }
        }
        this.strikeStab = findMethod(unstableClass, "c", Player.class, Location.class);
        this.strikeWither = findMethod(unstableClass, "d", Player.class, Location.class);
        try {
            Method identify = unstableClass.getDeclaredMethod("b", ItemStack.class);
            if (Modifier.isStatic(identify.getModifiers()) && identify.getReturnType() == String.class) {
                identify.setAccessible(true);
                this.orbitalIdOfItem = identify;
            }
        } catch (Throwable ignored) {
        }
        if (this.itemFactory == null) {
            throw new IllegalStateException("Orbital item factory (ItemStack a(String)) not found");
        }
        if (this.strikeNuke == null || this.strikeStab == null || this.strikeWither == null || this.strikeMob == null) {
            throw new IllegalStateException("Orbital methods not found (nuke=" + (this.strikeNuke != null) + ", stab=" + (this.strikeStab != null) + ", wither=" + (this.strikeWither != null) + ", mob=" + (this.strikeMob != null) + ")");
        }
        for (Method method : new Method[]{this.itemFactory, this.strikeNuke, this.strikeStab, this.strikeWither, this.strikeMob}) {
            method.setAccessible(true);
        }
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... params) throws NoSuchMethodException {
        return owner.getDeclaredMethod(name, params);
    }

    private static Object findRelicInstance(Class<?> relic) throws Exception {
        for (Method method : relic.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0 && relic.isAssignableFrom(method.getReturnType())) {
                method.setAccessible(true);
                Object value = method.invoke(null);
                if (value != null) {
                    return value;
                }
            }
        }
        for (Field field : relic.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && relic.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                Object value = field.get(null);
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    private static Map<?, ?> findModuleMap(Class<?> relic, Object instance) throws Exception {
        for (Field field : relic.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            field.setAccessible(true);
            Object value = field.get(instance);
            if (value == null) {
                continue;
            }
            for (Field mapField : value.getClass().getDeclaredFields()) {
                if (!Modifier.isStatic(mapField.getModifiers()) && Map.class.isAssignableFrom(mapField.getType())) {
                    mapField.setAccessible(true);
                    Object mapValue = mapField.get(value);
                    if (mapValue instanceof Map<?, ?> map) {
                        if (map.containsKey("bots") || map.containsKey("unstable") || findModuleById(map, "bots") != null) {
                            return map;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static Object findModuleById(Map<?, ?> modules, String id) {
        for (Object module : modules.values()) {
            if (module != null && id.equals(moduleId(module))) {
                return module;
            }
        }
        return null;
    }

    private static String moduleId(Object module) {
        for (Class<?> c = module.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(module);
                    if (value instanceof String s && (s.equals("bots") || s.equals("unstable"))) {
                        return s;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static Class<?> secondTypeArgument(Field field) {
        Type generic = field.getGenericType();
        if (generic instanceof ParameterizedType parameterized) {
            Type[] args = parameterized.getActualTypeArguments();
            if (args.length == 2 && args[1] instanceof Class<?> type) {
                return type;
            }
        }
        return null;
    }

    private static boolean hasFieldOfTypeName(Class<?> type, String simpleName) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (field.getType().getSimpleName().equals(simpleName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Class<?> findBotClass(Class<?> botsModuleClass) {
        for (Class<?> c = botsModuleClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Map.class.isAssignableFrom(field.getType())) {
                    Class<?> valueType = secondTypeArgument(field);
                    if (valueType != null && hasFieldOfTypeName(valueType, "Mannequin")) {
                        return valueType;
                    }
                }
            }
        }
        // nested classes are not visible via reflection listing; try $a.. candidates
        for (int i = 0; i < 26; i++) {
            try {
                Class<?> nested = Class.forName(botsModuleClass.getName() + "$" + (char) ('a' + i), false, botsModuleClass.getClassLoader());
                if (hasFieldOfTypeName(nested, "Mannequin") && hasFieldOfTypeName(nested, "Inventory")) {
                    return nested;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Field findFieldByTypeName(Class<?> owner, String simpleTypeName, String preferredName) {
        try {
            Field named = owner.getDeclaredField(preferredName);
            if (named.getType().getSimpleName().equals(simpleTypeName)) {
                return named;
            }
        } catch (Throwable ignored) {
        }
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (field.getType().getSimpleName().equals(simpleTypeName)) {
                    return field;
                }
            }
        }
        return null;
    }

    private static Field findInventoryField(Class<?> owner) {
        try {
            Field named = owner.getDeclaredField("C");
            if (Inventory.class.isAssignableFrom(named.getType())) {
                return named;
            }
        } catch (Throwable ignored) {
        }
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Inventory.class.isAssignableFrom(field.getType())) {
                    return field;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ bot / API / kit helpers

    private List<Object> snapshotBots() {
        if (this.botsMap == null) {
            return List.of();
        }
        synchronized (this.botsMap) {
            return new ArrayList<>(this.botsMap.values());
        }
    }

    private String botName(Object bot) {
        try {
            if (this.botNameField != null) {
                Object name = this.botNameField.get(bot);
                if (name instanceof String s && !s.isEmpty()) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object entity = this.botEntityField.get(bot);
            if (entity instanceof Entity e && e.getName() != null) {
                return e.getName();
            }
        } catch (Throwable ignored) {
        }
        return "Bot";
    }

    private static Object getField(Field field, Object target) {
        try {
            return field.get(target);
        } catch (Throwable failure) {
            return null;
        }
    }

    private Object findBotObject(Entity entity) {
        if (entity == null) {
            return null;
        }
        for (Object bot : this.snapshotBots()) {
            Object botEntity = getField(this.botEntityField, bot);
            if (botEntity instanceof Entity e && e.getUniqueId().equals(entity.getUniqueId())) {
                return bot;
            }
        }
        return null;
    }

    public boolean isKnownBot(Entity entity) {
        return this.hooked && this.findBotObject(entity) != null;
    }

    public List<Entity> getBotEntities() {
        List<Entity> result = new ArrayList<>();
        if (!this.hooked) {
            return result;
        }
        for (Object bot : this.snapshotBots()) {
            Object entity = getField(this.botEntityField, bot);
            if (entity instanceof Entity e && e.isValid() && !e.isDead()) {
                result.add(e);
            }
        }
        return result;
    }

    /** Called by {@link me.jskat.homebasebotorbitals.api.BotOrbitalsApi}; fires the event too. */
    public boolean triggerForced(Entity botEntity, String orbitalId, Location location) {
        if (!this.hooked || botEntity == null || location == null || orbitalId == null) {
            return false;
        }
        String normalized = normalizeOrbital(orbitalId);
        if (normalized == null) {
            return false;
        }
        Object bot = this.findBotObject(botEntity);
        if (bot == null) {
            return false;
        }
        Object targetObj = getField(this.botTargetField, bot);
        LivingEntity target = targetObj instanceof LivingEntity living && living.isValid() ? living : null;
        return this.triggerForcedBot(bot, botEntity, normalized, location, target);
    }

    private boolean triggerForcedBot(Object bot, Entity botEntity, String orbitalId, Location location, LivingEntity target) {
        return this.startActivation(bot, botEntity, orbitalId, location, target, true);
    }

    /**
     * Starts an orbital activation: fires BotOrbitalEvent, checks the bot really has
     * the matching orbital item in its inventory, takes it out, puts it in the bot's
     * hand (held item override kd/ke + startUsingItem) for activate-ticks, then fires.
     */
    private boolean startActivation(Object bot, Entity botEntity, String orbitalId, Location location, LivingEntity target, boolean triggered) {
        try {
            if (botEntity == null || !botEntity.isValid() || botEntity.isDead() || location == null) {
                return false;
            }
            UUID botId = botEntity.getUniqueId();
            if (this.activations.containsKey(botId)) {
                return false;
            }
            // Holding an orbital item in the inventory is what grants the ability to fire it,
            // so any bot carrying one may activate it (only auto-supply is commander-only).
            if (this.botUseCounts.getOrDefault(botId, 0) >= this.maxUsesPerBot()) {
                return false;
            }
            // Global rate limits: no new orbital may start while another is still activating
            // (max-concurrent-orbitals) or during the global cooldown window.
            int maxConcurrent = Math.max(1, this.getConfig().getInt("max-concurrent-orbitals", 1));
            if (this.activations.size() >= maxConcurrent || this.tickCounter < this.nextGlobalUseTick) {
                return false;
            }
            Inventory inventory = (Inventory) this.botInventoryField.get(bot);
            if (inventory == null) {
                return false;
            }
            Player caster = this.casterFor(bot, botEntity);
            BotOrbitalEvent event = new BotOrbitalEvent(botEntity, caster, target, orbitalId, location);
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled()) {
                return false;
            }
            String finalOrbital = normalizeOrbital(event.getOrbitalId());
            if (finalOrbital == null) {
                return false;
            }
            Location finalLocation = event.getLocation();
            Player finalCaster = event.getCaster();
            if (finalCaster == null && !finalOrbital.equals("creaking_orbital") && !finalOrbital.equals("warden_orbital")) {
                finalCaster = this.casterFor(bot, botEntity);
            }
            if (finalCaster == null && !finalOrbital.equals("creaking_orbital") && !finalOrbital.equals("warden_orbital")) {
                return false;
            }
            // The bot must actually carry this orbital item in its inventory.
            int slot = this.findTaggedSlot(inventory, finalOrbital);
            if (slot < 0) {
                return false;
            }
            ItemStack stack = inventory.getItem(slot);
            if (stack == null) {
                return false;
            }
            ItemStack heldItem = stack.clone();
            heldItem.setAmount(1);
            // Using it takes the whole orbital rod out of the inventory (one use only).
            inventory.setItem(slot, null);

            int duration = Math.max(1, this.getConfig().getInt("activate-ticks", 10));
            this.activations.put(botId, new Activation(bot, botEntity, botId, finalOrbital, finalLocation.clone(), finalCaster, target, heldItem, this.tickCounter, duration));
            // Reserve the global cooldown from the start of the activation so several bots
            // cannot all begin (and then all fire) on the same tick.
            // Reserve the global cooldown from the start of the activation so several bots
            // cannot all begin (and then all fire) on the same tick.
            this.nextGlobalUseTick = Math.max(this.nextGlobalUseTick, this.tickCounter + this.globalCooldownTicks());
            this.holdItem(bot, botEntity, heldItem, duration);
            if (botEntity instanceof LivingEntity living) {
                try {
                    living.getWorld().playSound(living.getLocation(), Sound.ENTITY_FISHING_BOBBER_THROW, SoundCategory.PLAYERS, 0.6F, 1.0F);
                } catch (Throwable ignored) {
                }
            }
            if (this.getConfig().getBoolean("debug", false)) {
                this.getLogger().info(botEntity.getName() + " is holding out " + finalOrbital + " and activating it (" + duration + " ticks)" + (triggered ? " [triggered]" : ""));
            }
            return true;
        } catch (Throwable failure) {
            this.getLogger().warning("Triggered orbital failed: " + failure);
            return false;
        }
    }

    private void holdItem(Object bot, Entity entity, ItemStack item, int remainingTicks) {
        try {
            if (this.botHeldItemField != null && this.botHeldTicksField != null) {
                this.botHeldItemField.set(bot, item);
                this.botHeldTicksField.setInt(bot, Math.max(1, remainingTicks + 2));
            }
        } catch (Throwable ignored) {
        }
        this.syncBotHand(bot);
        if (entity instanceof LivingEntity living) {
            try {
                EntityEquipment equipment = living.getEquipment();
                if (equipment != null) {
                    equipment.setItemInMainHand(item);
                }
                if (!living.hasActiveItem()) {
                    living.startUsingItem(EquipmentSlot.HAND);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void clearHeldItem(Object bot, Entity entity) {
        try {
            if (this.botHeldItemField != null && this.botHeldTicksField != null) {
                this.botHeldItemField.set(bot, null);
                this.botHeldTicksField.setInt(bot, 0);
            }
        } catch (Throwable ignored) {
        }
        if (entity instanceof LivingEntity living) {
            try {
                living.clearActiveItem();
            } catch (Throwable ignored) {
            }
        }
        this.syncBotHand(bot);
    }

    private void syncBotHand(Object bot) {
        try {
            if (this.botSyncHandMethod != null) {
                this.botSyncHandMethod.invoke(this.botsModule, bot);
            }
        } catch (Throwable ignored) {
        }
    }

    private void tickActivations() {
        if (this.activations.isEmpty()) {
            return;
        }
        for (Activation activation : new ArrayList<>(this.activations.values())) {
            if (!activation.entity.isValid() || activation.entity.isDead()) {
                this.activations.remove(activation.botId);
                continue;
            }
            int elapsed = this.tickCounter - activation.startTick;
            if (elapsed >= activation.duration) {
                this.completeActivation(activation);
            } else {
                this.holdItem(activation.bot, activation.entity, activation.item, activation.duration - elapsed);
            }
        }
    }

    private void completeActivation(Activation activation) {
        this.activations.remove(activation.botId);
        this.clearHeldItem(activation.bot, activation.entity);
        if (activation.entity instanceof LivingEntity living) {
            try {
                living.getWorld().playSound(living.getLocation(), Sound.ENTITY_FISHING_BOBBER_RETRIEVE, SoundCategory.PLAYERS, 0.6F, 1.0F);
            } catch (Throwable ignored) {
            }
        }
        boolean fired = this.fireOrbital(activation.orbitalId, activation.caster, activation.location, activation.entity);
        long now = this.tickCounter;
        if (fired) {
            this.botUseCounts.merge(activation.botId, 1, Integer::sum);
            this.botCooldowns.put(activation.botId, now + Math.max(1L, this.getConfig().getLong("per-bot-cooldown-ticks", 60L)));
            this.nextGlobalUseTick = Math.max(this.nextGlobalUseTick, now + this.globalCooldownTicks());
            if (this.getConfig().getBoolean("debug", false)) {
                this.getLogger().info(activation.entity.getName() + " activated " + activation.orbitalId + " at " + activation.location.getBlockX() + " " + activation.location.getBlockY() + " " + activation.location.getBlockZ());
            }
        } else {
            // Couldn't fire: give the held orbital back to the bot.
            try {
                Inventory inventory = (Inventory) this.botInventoryField.get(activation.bot);
                if (inventory == null || !this.addToInventory(inventory, activation.item)) {
                    activation.entity.getWorld().dropItemNaturally(activation.entity.getLocation(), activation.item);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class Activation {
        final Object bot;
        final Entity entity;
        final UUID botId;
        final String orbitalId;
        final Location location;
        final Player caster;
        final LivingEntity target;
        final ItemStack item;
        final int startTick;
        final int duration;

        Activation(Object bot, Entity entity, UUID botId, String orbitalId, Location location, Player caster, LivingEntity target, ItemStack item, int startTick, int duration) {
            this.bot = bot;
            this.entity = entity;
            this.botId = botId;
            this.orbitalId = orbitalId;
            this.location = location;
            this.caster = caster;
            this.target = target;
            this.item = item;
            this.startTick = startTick;
            this.duration = duration;
        }
    }

    /** Adds the "Orbitals" saved bot kit to a player's Homebase Spawn-page kit list. Returns its name (or null). */
    public String ensureOrbitalKit(Player player) {
        if (!this.kitHookAvailable || this.savedKitsManager == null || player == null) {
            return null;
        }
        try {
            String kitName = this.getConfig().getString("kit.name", "Orbitals");
            if (kitName == null || kitName.isBlank()) {
                kitName = "Orbitals";
            }
            Object state = this.savedKitsState.invoke(this.savedKitsManager, player);
            if (state == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, ItemStack[]> kits = (Map<String, ItemStack[]>) this.savedKitsMap.get(state);
            if (kits == null) {
                return null;
            }
            boolean changed = false;
            if (!kits.containsKey(kitName)) {
                kits.put(kitName, this.buildOrbitalKit());
                changed = true;
            }
            if (changed) {
                try {
                    if (this.savedKitsSave != null) {
                        this.savedKitsSave.invoke(this.savedKitsManager);
                    }
                    if (this.savedKitsSaveNow != null) {
                        this.savedKitsSaveNow.invoke(this.savedKitsManager);
                    }
                } catch (Throwable ignored) {
                }
            }
            return kitName;
        } catch (Throwable failure) {
            if (this.getConfig().getBoolean("debug", false)) {
                this.getLogger().warning("Couldn't add the Orbitals bot kit: " + failure);
            }
            return null;
        }
    }

    private ItemStack[] buildOrbitalKit() {
        ItemStack[] kit = new ItemStack[41];
        List<String> kitOrbitals = List.of("orbital_strike", "stabshot", "wither_orbital", "creaking_orbital", "warden_orbital");
        int limit = Math.min(this.maxOrbitalsPerBot(), kitOrbitals.size());
        for (int i = 0; i < limit; i++) {
            kit[i] = this.createNativeOrbital(kitOrbitals.get(i));
        }
        kit[5] = this.enchanted(new ItemStack(Material.NETHERITE_SWORD),
            Enchantment.SHARPNESS, 5, Enchantment.FIRE_ASPECT, 2, Enchantment.LOOTING, 3, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1);
        kit[6] = new ItemStack(Material.GOLDEN_APPLE, 32);
        kit[7] = new ItemStack(Material.ENDER_PEARL, 16);
        kit[8] = new ItemStack(Material.TOTEM_OF_UNDYING);
        for (int i = 9; i <= 11; i++) {
            kit[i] = this.potion(PotionType.STRONG_STRENGTH, 1);
        }
        for (int i = 12; i <= 14; i++) {
            kit[i] = this.potion(PotionType.STRONG_SWIFTNESS, 1);
        }
        for (int i = 15; i <= 17; i++) {
            kit[i] = this.potion(PotionType.LONG_FIRE_RESISTANCE, 1);
        }
        kit[18] = new ItemStack(Material.COBWEB, 64);
        kit[19] = new ItemStack(Material.COBWEB, 64);
        kit[20] = new ItemStack(Material.COOKED_BEEF, 64);
        kit[21] = new ItemStack(Material.FIREWORK_ROCKET, 64);
        kit[22] = new ItemStack(Material.FIREWORK_ROCKET, 64);
        kit[23] = new ItemStack(Material.ELYTRA);
        kit[24] = new ItemStack(Material.TOTEM_OF_UNDYING);
        kit[25] = new ItemStack(Material.ENCHANTED_GOLDEN_APPLE, 8);
        kit[36] = this.enchanted(new ItemStack(Material.NETHERITE_BOOTS), Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1, Enchantment.FEATHER_FALLING, 4);
        kit[37] = this.enchanted(new ItemStack(Material.NETHERITE_LEGGINGS), Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1);
        kit[38] = this.enchanted(new ItemStack(Material.NETHERITE_CHESTPLATE), Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1);
        kit[39] = this.enchanted(new ItemStack(Material.NETHERITE_HELMET), Enchantment.PROTECTION, 4, Enchantment.UNBREAKING, 3, Enchantment.MENDING, 1, Enchantment.RESPIRATION, 3);
        kit[40] = new ItemStack(Material.TOTEM_OF_UNDYING);
        return kit;
    }

    private ItemStack createNativeOrbital(String id) {
        try {
            Object result = this.itemFactory.invoke(this.unstableModule, id);
            if (result instanceof ItemStack stack) {
                return stack;
            }
        } catch (Throwable failure) {
            this.getLogger().warning("Couldn't create orbital item '" + id + "' for kit: " + failure);
        }
        return null;
    }

    private ItemStack enchanted(ItemStack item, Object... pairs) {
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i] instanceof Enchantment enchantment && pairs[i + 1] instanceof Integer level) {
                item.addUnsafeEnchantment(enchantment, level);
            }
        }
        return item;
    }

    private ItemStack potion(PotionType type, int amount) {
        ItemStack item = new ItemStack(Material.SPLASH_POTION, amount);
        if (item.getItemMeta() instanceof PotionMeta meta) {
            meta.setBasePotionType(type);
            item.setItemMeta(meta);
        }
        return item;
    }

    // ------------------------------------------------------------------ behaviour

    private void tick() {
        if (!this.isEnabled() || !this.hooked || !this.getConfig().getBoolean("enabled", true)) {
            return;
        }
        this.tickCounter++;
        try {
            this.tickActivations();
            this.processPendingGrants();
            if (!this.activeEffects.isEmpty()) {
                this.activeEffects.removeIf(effect -> this.tickCounter > effect.expiresTick);
            }
            long interval = Math.max(1L, this.getConfig().getLong("check-interval-ticks", 10L));
            if ((this.tickCounter - 1L) % interval != 0L) {
                return;
            }
            boolean give = this.getConfig().getBoolean("give-orbitals", true);
            List<Object> bots = this.snapshotBots();
            if (this.tickCounter % 5 == 0) {
                this.pruneState(bots);
            }
            for (Object bot : bots) {
                if (bot == null) {
                    continue;
                }
                Entity botEntity = null;
                Object entityObj = getField(this.botEntityField, bot);
                if (entityObj instanceof Entity e && e.isValid() && !e.isDead()) {
                    botEntity = e;
                    this.updateEngagement(bot, e);
                }
                this.enforceOrbitalLimit(bot);
                if (botEntity != null) {
                    // Putting a new orbital into the bot's inventory (by hand, kit or gift)
                    // gives it the ability to fire it, even if it already used an earlier one.
                    try {
                        Inventory inv = (Inventory) this.botInventoryField.get(bot);
                        if (inv != null) {
                            UUID id = botEntity.getUniqueId();
                            int current = this.countAllOrbitals(inv);
                            Integer previous = this.lastOrbitalCount.put(id, current);
                            if (previous != null && current > previous) {
                                this.botUseCounts.remove(id);
                                this.botCooldowns.remove(id);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (give) {
                    this.topUpBot(bot);
                }
                this.tryUseOrbital(bot);
            }
        } catch (Throwable failure) {
            this.getLogger().warning("Bot orbital tick failed: " + failure);
        }
    }

    private void pruneState(List<Object> bots) {
        Set<UUID> alive = new HashSet<>();
        for (Object bot : bots) {
            try {
                Object entity = this.botEntityField.get(bot);
                if (entity instanceof Entity e && e.isValid() && !e.isDead()) {
                    alive.add(e.getUniqueId());
                }
            } catch (Throwable ignored) {
            }
        }
        this.botCooldowns.keySet().removeIf(id -> !alive.contains(id));
        this.botUseCounts.keySet().removeIf(id -> !alive.contains(id));
        this.lastOrbitalCount.keySet().removeIf(id -> !alive.contains(id));
        this.engagedSince.keySet().removeIf(id -> !alive.contains(id));
        this.botTopUpTime.keySet().removeIf(id -> !alive.contains(id));
    }

    private void topUpBot(Object bot) {
        try {
            if (this.onlyCommanders() && !this.isCommander(bot)) {
                return;
            }
            Object entity = this.botEntityField.get(bot);
            if (!(entity instanceof Entity mannequin)) {
                return;
            }
            Long last = this.botTopUpTime.get(mannequin.getUniqueId());
            long refillSeconds = this.getConfig().getLong("refill-seconds", 0L);
            if (last != null) {
                if (refillSeconds <= 0L || System.currentTimeMillis() - last < refillSeconds * 1000L) {
                    return;
                }
            }
            Inventory inventory = (Inventory) this.botInventoryField.get(bot);
            if (inventory == null) {
                return;
            }
            this.enforceOrbitalLimit(bot);
            List<String> orbitals = this.configuredOrbitals();
            int per = Math.max(1, this.getConfig().getInt("uses-per-orbital", 1));
            int capacity = Math.max(0, this.maxOrbitalsPerBot() - this.countAllOrbitals(inventory));
            for (String id : orbitals) {
                if (capacity <= 0) {
                    break;
                }
                int have = this.countTagged(inventory, id);
                int need = Math.min(per - have, capacity);
                if (need <= 0) {
                    continue;
                }
                ItemStack item = this.createOrbitalItem(id);
                if (item == null) {
                    continue;
                }
                for (int n = 0; n < need; n++) {
                    if (!this.addToInventory(inventory, item.clone())) {
                        capacity = 0;
                        break;
                    }
                    capacity--;
                }
            }
            this.botTopUpTime.put(mannequin.getUniqueId(), System.currentTimeMillis());
        } catch (Throwable failure) {
            if (this.getConfig().getBoolean("debug", false)) {
                this.getLogger().warning("Couldn't give orbitals to a bot: " + failure);
            }
        }
    }

    private List<String> configuredOrbitals() {
        List<String> result = new ArrayList<>();
        for (String id : this.getConfig().getStringList("orbitals")) {
            String clean = id.toLowerCase(Locale.ROOT).trim();
            if (SUPPORTED.contains(clean) && !result.contains(clean)) {
                result.add(clean);
            }
        }
        return result;
    }

    private ItemStack createOrbitalItem(String id) {
        try {
            Object result = this.itemFactory.invoke(this.unstableModule, id);
            if (!(result instanceof ItemStack stack)) {
                return null;
            }
            ItemStack copy = stack.clone();
            ItemMeta meta = copy.getItemMeta();
            if (meta != null) {
                meta.getPersistentDataContainer().set(this.orbitalKey, PersistentDataType.STRING, id);
                copy.setItemMeta(meta);
            }
            return copy;
        } catch (Throwable failure) {
            this.getLogger().warning("Couldn't create orbital item '" + id + "': " + failure);
            return null;
        }
    }

    private int countTagged(Inventory inventory, String id) {
        int count = 0;
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (id.equals(this.tagOf(inventory.getItem(slot)))) {
                ItemStack stack = inventory.getItem(slot);
                count += stack == null ? 0 : stack.getAmount();
            }
        }
        return count;
    }

    private String tagOf(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return null;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return null;
        }
        String tag = meta.getPersistentDataContainer().get(this.orbitalKey, PersistentDataType.STRING);
        if (tag != null) {
            return tag;
        }
        // Any orbital rod created by Homebase itself (e.g. from a saved kit) is recognised too.
        if (this.orbitalIdOfItem != null) {
            try {
                Object id = this.orbitalIdOfItem.invoke(null, stack);
                if (id instanceof String s && !s.isBlank()) {
                    return s;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private boolean addToInventory(Inventory inventory, ItemStack item) {
        int start = Math.min(9, inventory.getSize());
        for (int slot = start; slot < inventory.getSize(); slot++) {
            ItemStack current = inventory.getItem(slot);
            if (current == null || current.getType().isAir()) {
                inventory.setItem(slot, item);
                return true;
            }
        }
        for (int slot = 0; slot < start; slot++) {
            ItemStack current = inventory.getItem(slot);
            if (current == null || current.getType().isAir()) {
                inventory.setItem(slot, item);
                return true;
            }
        }
        return false;
    }

    private int findTaggedSlot(Inventory inventory, String id) {
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (id.equals(this.tagOf(inventory.getItem(slot)))) {
                return slot;
            }
        }
        return -1;
    }

    private void consumeTagged(Inventory inventory, int slot) {
        ItemStack stack = inventory.getItem(slot);
        if (stack == null) {
            return;
        }
        int amount = stack.getAmount() - 1;
        if (amount <= 0) {
            inventory.setItem(slot, null);
        } else {
            stack.setAmount(amount);
            inventory.setItem(slot, stack);
        }
    }

    private void tryUseOrbital(Object bot) {
        try {
            Object entityObj = this.botEntityField.get(bot);
            if (!(entityObj instanceof Entity botEntity) || !botEntity.isValid() || botEntity.isDead()) {
                return;
            }
            UUID botId = botEntity.getUniqueId();
            if (this.activations.containsKey(botId)) {
                return;
            }
            if (!this.engagedLongEnough(botEntity)) {
                if (this.getConfig().getBoolean("debug", false) && this.isEngagedInFight(bot)) {
                    Integer since = this.engagedSince.get(botId);
                    int need = Math.max(0, this.getConfig().getInt("combat-seconds-before-orbital", 30)) * 20;
                    long held = since == null ? 0 : this.tickCounter - since;
                    this.getLogger().info(botEntity.getName() + " waiting to use an orbital: engaged " + Math.round(held / 20.0) + "/" + (need / 20) + "s");
                }
                return;
            }
            Object targetObj = this.botTargetField.get(bot);
            if (!(targetObj instanceof LivingEntity target) || !target.isValid() || target.isDead()) {
                return;
            }
            if (!target.getWorld().equals(botEntity.getWorld())) {
                return;
            }
            boolean botTarget = this.isBotTarget(target);
            double distance = target.getLocation().distance(botEntity.getLocation());
            double min = botTarget
                ? this.getConfig().getDouble("good-idea.min-target-distance-bots", 0.0)
                : this.getConfig().getDouble("min-target-distance", 5.0);
            double max = this.getConfig().getDouble("max-target-distance", 64.0);
            if (distance < min || distance > max) {
                return;
            }
            long now = this.tickCounter;
            long readyAt = this.botCooldowns.getOrDefault(botId, 0L);
            if (now < readyAt || now < this.nextGlobalUseTick) {
                return;
            }
            Inventory inventory = (Inventory) this.botInventoryField.get(bot);
            if (inventory == null) {
                return;
            }
            // The bot must be carrying an orbital item in its inventory and it must be a good idea to use it.
            // Any supported orbital item present in the inventory counts (wither, strike, stab, creaking, warden),
            // whether it was auto-supplied or placed there by hand / given / from a kit.
            List<String> carried = new ArrayList<>();
            for (int slot = 0; slot < inventory.getSize(); slot++) {
                String raw = this.tagOf(inventory.getItem(slot));
                if (raw == null) {
                    continue;
                }
                String id = normalizeOrbital(raw);
                if (id != null && SUPPORTED.contains(id) && !carried.contains(id)) {
                    carried.add(id);
                }
            }
            String chosen = null;
            for (String id : carried) {
                if (!this.isGoodIdea(bot, botEntity, target, id, distance)) {
                    if (this.getConfig().getBoolean("debug", false)) {
                        this.getLogger().info(botEntity.getName() + " skipped " + id + " on " + target.getName() + " (not a good idea: distance " + Math.round(distance) + ", target hp " + Math.round(target.getHealth() + target.getAbsorptionAmount()) + ")");
                    }
                    continue;
                }
                chosen = id;
                break;
            }
            if (chosen == null) {
                return;
            }
            double chance = this.getConfig().getDouble("use-chance", 0.8);
            if (chance < 1.0 && ThreadLocalRandomHolder.RANDOM.nextDouble() >= chance) {
                return;
            }
            Location targetLocation = target.getLocation().clone();
            if (this.startActivation(bot, botEntity, chosen, targetLocation, target, false) && this.getConfig().getBoolean("debug", false)) {
                this.getLogger().info(botEntity.getName() + " picked " + chosen + " for " + target.getName() + " (" + Math.round(distance) + " blocks)");
            }
        } catch (Throwable failure) {
            if (this.getConfig().getBoolean("debug", false)) {
                this.getLogger().warning("Bot orbital use failed: " + failure);
            }
        }
    }

    private Player casterFor(Object bot, Entity botEntity) {
        try {
            Object ownerId = this.botOwnerField.get(bot);
            if (ownerId instanceof UUID uuid) {
                Player owner = Bukkit.getPlayer(uuid);
                if (owner != null && owner.isOnline()) {
                    return owner;
                }
            }
        } catch (Throwable ignored) {
        }
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            return null;
        }
        Player fallback = null;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (fallback == null || (player.getWorld().equals(botEntity.getWorld()) && player.getLocation().distanceSquared(botEntity.getLocation()) < fallback.getLocation().distanceSquared(botEntity.getLocation()))) {
                fallback = player;
            }
        }
        return fallback;
    }

    private boolean fireOrbital(String id, Player caster, Location location, Entity botEntity) {
        try {
            switch (id) {
                case "orbital_strike": {
                    if (caster == null) {
                        return false;
                    }
                    this.strikeNuke.invoke(this.unstableModule, caster, location, botEntity);
                    this.registerEffect(caster, botEntity, location);
                    return true;
                }
                case "stabshot": {
                    if (caster == null) {
                        return false;
                    }
                    this.strikeStab.invoke(this.unstableModule, caster, location);
                    this.registerEffect(caster, botEntity, location);
                    return true;
                }
                case "wither_orbital": {
                    if (caster == null) {
                        return false;
                    }
                    this.strikeWither.invoke(this.unstableModule, caster, location);
                    this.registerEffect(caster, botEntity, location);
                    return true;
                }
                case "creaking_orbital": {
                    this.strikeMob.invoke(this.unstableModule, location, false);
                    this.registerEffect(null, botEntity, location);
                    return true;
                }
                case "warden_orbital": {
                    this.strikeMob.invoke(this.unstableModule, location, true);
                    this.registerEffect(null, botEntity, location);
                    return true;
                }
                default:
                    return false;
            }
        } catch (Throwable failure) {
            this.getLogger().warning("Orbital '" + id + "' failed: " + failure);
            if (this.getConfig().getBoolean("debug", false)) {
                failure.printStackTrace();
            }
            return false;
        }
    }

    private void registerEffect(Player caster, Entity botEntity, Location location) {
        try {
            String botName = "Bot";
            Object bot = this.findBotObject(botEntity);
            if (bot != null) {
                botName = this.botName(bot);
            } else if (botEntity.getCustomName() != null) {
                botName = botEntity.getCustomName();
            } else if (botEntity.getName() != null) {
                botName = botEntity.getName();
            }
            int ticks = Math.max(20, this.getConfig().getInt("attribution-ticks", 240));
            double radius = Math.max(8.0, this.getConfig().getDouble("attribution-radius", 96.0));
            this.activeEffects.add(new OrbitalEffect(
                caster == null ? null : caster.getUniqueId(),
                botEntity,
                botName,
                location,
                radius * radius,
                this.tickCounter + ticks
            ));
        } catch (Throwable ignored) {
        }
    }

    private static String normalizeOrbital(String raw) {
        if (raw == null) {
            return null;
        }
        String id = raw.toLowerCase(Locale.ROOT).trim();
        return switch (id) {
            case "nuke", "orbital", "orbital_strike" -> "orbital_strike";
            case "stab", "stabshot" -> "stabshot";
            case "wither", "wither_orbital" -> "wither_orbital";
            case "creaking", "creaking_orbital" -> "creaking_orbital";
            case "warden", "warden_orbital" -> "warden_orbital";
            default -> SUPPORTED.contains(id) ? id : null;
        };
    }

    private static final class ThreadLocalRandomHolder {
        static final java.util.concurrent.ThreadLocalRandom RANDOM = java.util.concurrent.ThreadLocalRandom.current();
    }
}
