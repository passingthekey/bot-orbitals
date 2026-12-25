package me.jskat.homebasebotorbitals.api;

import java.util.List;
import me.jskat.homebasebotorbitals.BotOrbitalsPlugin;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;

/**
 * Public API for other plugins / scripts.
 *
 * Example (Java):
 *   boolean fired = BotOrbitalsApi.triggerBotOrbital(botEntity, "orbital_strike", target.getLocation());
 *
 * This still fires {@link me.jskat.homebasebotorbitals.event.BotOrbitalEvent},
 * so event listeners can cancel or modify it first.
 */
public final class BotOrbitalsApi {
    private BotOrbitalsApi() {
    }

    /** Forces a Homebase bot entity to use an orbital at a location. Returns true if it fired. */
    public static boolean triggerBotOrbital(Entity bot, String orbitalId, Location location) {
        BotOrbitalsPlugin plugin = BotOrbitalsPlugin.getInstance();
        return plugin != null && plugin.triggerForced(bot, orbitalId, location);
    }

    /** Forces a Homebase bot entity to use an orbital on a target entity. */
    public static boolean triggerBotOrbital(Entity bot, String orbitalId, LivingEntity target) {
        if (target == null) {
            return false;
        }
        return triggerBotOrbital(bot, orbitalId, target.getLocation());
    }

    /** All live Homebase bot entities (Mannequins). */
    public static List<Entity> getBots() {
        BotOrbitalsPlugin plugin = BotOrbitalsPlugin.getInstance();
        return plugin == null ? List.of() : plugin.getBotEntities();
    }

    /** True if the entity is a known Homebase bot. */
    public static boolean isBot(Entity entity) {
        BotOrbitalsPlugin plugin = BotOrbitalsPlugin.getInstance();
        return plugin != null && plugin.isKnownBot(entity);
    }
}
