package me.jskat.homebasebotorbitals.event;

import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * Fired whenever a Homebase bot (Mannequin) is about to use an orbital
 * (both from its combat AI and through {@code BotOrbitalsApi.triggerBotOrbital}).
 *
 * Listeners can cancel it to stop the orbiral, or change the orbital id,
 * target location or caster player before it fires.
 */
public final class BotOrbitalEvent
extends Event
implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();

    private final Entity bot;
    private final UUID botId;
    private final LivingEntity target;
    private String orbitalId;
    private Location location;
    private Player caster;
    private boolean cancelled;

    public BotOrbitalEvent(@NotNull Entity bot, Player caster, LivingEntity target, @NotNull String orbitalId, @NotNull Location location) {
        this.bot = bot;
        this.botId = bot.getUniqueId();
        this.caster = caster;
        this.target = target;
        this.orbitalId = orbitalId;
        this.location = location.clone();
    }

    /** The bot Mannequin entity about to use the orbital. */
    @NotNull
    public Entity getBot() {
        return this.bot;
    }

    @NotNull
    public UUID getBotId() {
        return this.botId;
    }

    /** The bot's current combat target, or null when triggered manually. */
    public LivingEntity getTarget() {
        return this.target;
    }

    /** Orbital id: orbital_strike, stabshot, wither_orbital, creaking_orbital, warden_orbital. */
    @NotNull
    public String getOrbitalId() {
        return this.orbitalId;
    }

    public void setOrbitalId(@NotNull String orbitalId) {
        this.orbitalId = orbitalId;
    }

    @NotNull
    public Location getLocation() {
        return this.location.clone();
    }

    public void setLocation(@NotNull Location location) {
        this.location = location.clone();
    }

    public Player getCaster() {
        return this.caster;
    }

    public void setCaster(Player caster) {
        this.caster = caster;
    }

    @Override
    public boolean isCancelled() {
        return this.cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    @NotNull
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    @NotNull
    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
