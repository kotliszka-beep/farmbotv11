package dev.farmhand;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;

import java.util.*;

public class Bot {
    private static final double REACH = 4.3;

    public String status = "Idle";
    public int done;
    /** Ripe count of every field, top to bottom, for the status box. */
    public String layerInfo = "";
    private boolean running, mining, depositing;
    private List<BlockPos> path;
    private BlockPos target, breaking, origin, openChest;
    private final Map<BlockPos, String> replantCustom = new HashMap<>();
    private boolean harvesting, backing;
    private int idleTicks;
    private boolean finishing;
    private final Set<BlockPos> triedChests = new HashSet<>();
    private int fleeing, fleeCooldown, retreat;
    private boolean warnedFood;
    private int stuck, fails, wait, eating;
    private String dimension;
    private final Set<BlockPos> skipped = new HashSet<>();
    private final Map<Integer, Integer> skippedDrops = new HashMap<>();
    private int dropId, dropTicks;
    /** Spots where planting failed, with the tick when they may be tried again. */
    private final Map<BlockPos, Integer> blockedSpots = new HashMap<>();
    private BlockPos planting, watched;
    private static final int NO_LAYER = Integer.MIN_VALUE;
    private int farmLayer = NO_LAYER, bestRipe;
    private int watchTicks, watchDone;
    private double watchBest;
    private boolean retried;
    private int plantSince;
    private final Map<BlockPos, Item> replant = new HashMap<>();
    private Minecraft mc;
    private LocalPlayer player;

    public boolean running() { return running; }
    public boolean isMining() { return running && mining; }

    public void toggle() {
        if (running) { stop("Stopped"); return; }
        boolean gather = Config.data.mode == Config.Mode.GATHER;
        boolean area = Config.data.a != null && Config.data.b != null;
        if (!gather && !area) { Config.say("Set both corners first"); return; }
        if (gather && (Config.data.gather == null || Config.data.chests.isEmpty())) { Config.say("Choose a block and a chest first"); return; }
        if (Config.data.mode == Config.Mode.FILL) {
            if (Config.data.fillBlock == null) { Config.say("Pick a block first"); return; }
            Config.say("Needs " + Config.fillNeeded() + " blocks, you have " + Config.fillHave());
        }
        BlockPos size = area ? Config.max().subtract(Config.min()) : BlockPos.ZERO;
        long volume = (size.getX() + 1L) * (size.getY() + 1L) * (size.getZ() + 1L);
        if (volume > 100_000) { Config.say("Area too big (max 100,000 blocks)"); return; }
        running = true;
        depositing = false;
        done = eating = wait = 0;
        skipped.clear();
        skippedDrops.clear();
        blockedSpots.clear();
        watched = null;
        retried = false;
        farmLayer = NO_LAYER;
        layerInfo = "";
        planting = null;
        replant.clear();
        replantCustom.clear();
        harvesting = false;
        finishing = false;
        triedChests.clear();
        fleeing = fleeCooldown = 0;
        warnedFood = false;
        origin = Minecraft.getInstance().player.blockPosition();
        resetPath();
        dimension = Minecraft.getInstance().level.dimension().identifier().toString();
        Config.say("Started " + Config.data.mode);
    }

    public void stop(String reason) {
        if (!running) return;
        running = mining = false;
        releaseKeys();
        if (mc != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
        status = "Idle";
        if (reason != null) Config.say(reason + (skipped.isEmpty() ? "" : " (" + skipped.size() + " blocks skipped)"));
    }

    private void releaseKeys() {
        var o = Minecraft.getInstance().options;
        o.keyUp.setDown(false);
        o.keyDown.setDown(false);
        o.keyJump.setDown(false);
        o.keyUse.setDown(false);
        o.keySprint.setDown(false);
    }

    private void resetPath() {
        path = null;
        target = null;
        stuck = fails = 0;
    }

    void tick(Minecraft client) {
        mc = client;
        player = mc.player;
        if (!running) {
            guardWhileIdle();
            return;
        }
        mining = false;
        releaseKeys();
        if (!player.isAlive() || !mc.level.dimension().identifier().toString().equals(dimension)) {
            stop("Stopped: you died or changed dimension");
            return;
        }
        if (player.isInLava()) { stop("Stopped: lava"); return; }
        if (player.getHealth() <= Config.data.stopHealth && fleeing == 0) {
            stop("Stopped for safety: low health");
            return;
        }
        // Pause while you use your own inventory.
        if (!depositing && mc.screen instanceof AbstractContainerScreen) { status = "Paused (inventory open)"; return; }
        // Waiting for something (e.g. crops): stand guard instead of running off.
        if (Config.data.guard && wait > 0 && guard()) return;
        if (fight()) return;
        if (flee()) return;
        if (Config.data.mode == Config.Mode.FARM && Config.data.layers && player.tickCount % 20 == 0) updateLayerInfo();
        if (wait > 0) { wait--; return; }
        if (eat()) return;
        if (Config.data.mode != Config.Mode.FILL && !depositing && Inv.freeSlots() <= Config.data.freeSlots && !Inv.toDeposit().isEmpty()) {
            if (Config.data.chests.isEmpty()) { stop("Inventory full and no chest set"); return; }
            depositing = true;
            resetPath();
        }
        if (!depositing && tossSeeds()) return;
        if (!depositing && watchdog()) return;
        if (depositing) deposit();
        else if (goBack()) return;
        else if (Config.data.mode == Config.Mode.GATHER) gather();
        else if (Config.data.mode == Config.Mode.FILL) fill();
        else if (Config.data.mode == Config.Mode.FARM) farm();
        else mine();
    }

    /** After a long trip the work area may be unloaded and look empty, so walk back first. */
    private boolean goBack() {
        boolean area = Config.data.a != null && Config.data.b != null;
        BlockPos min = area ? Config.min() : origin, max = area ? Config.max() : origin;
        var chunks = mc.level.getChunkSource();
        boolean loaded = true;
        for (int x : new int[]{min.getX(), max.getX()})
            for (int z : new int[]{min.getZ(), max.getZ()}) loaded &= chunks.hasChunk(x >> 4, z >> 4);
        BlockPos middle = new BlockPos((min.getX() + max.getX()) / 2, max.getY(), (min.getZ() + max.getZ()) / 2);
        if (loaded || Math.hypot(player.getX() - middle.getX(), player.getZ() - middle.getZ()) <= 8) return false;
        walk(middle, p -> Math.hypot(p.getX() - middle.getX(), p.getZ() - middle.getZ()) <= 8, Config.data.digThrough);
        return true;
    }

    private boolean dangerous(Entity e) {
        if (!(e instanceof Enemy) || !e.isAlive() || e.distanceTo(player) > 9
                || Math.abs(e.getY() - player.getY()) > 4) return false;
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
        // These leave you alone unless provoked.
        if (id.equals("enderman") || id.equals("zombified_piglin") || id.equals("piglin")) return false;
        return player.hasLineOfSight(e);
    }

    /** Bot is off: defend only after you have not touched the controls for 2 seconds. */
    private void guardWhileIdle() {
        var o = mc.options;
        if (backing) { o.keyDown.setDown(false); backing = false; }
        boolean busy = mc.screen != null || o.keyUp.isDown() || o.keyDown.isDown() || o.keyLeft.isDown()
                || o.keyRight.isDown() || o.keyJump.isDown() || o.keyAttack.isDown() || o.keyUse.isDown();
        idleTicks = busy ? 0 : idleTicks + 1;
        if (Config.data.guard && idleTicks > 40) guard();
    }

    /** Hits hostile mobs that come close, without chasing them. Never players. */
    private boolean guard() {
        if (backing) { mc.options.keyDown.setDown(false); backing = false; }
        if (retreat > 0) retreat--;
        Entity mob = null;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.distanceTo(player) < 4.5 && dangerous(e)
                    && (mob == null || e.distanceTo(player) < mob.distanceTo(player))) mob = e;
        }
        if (mob == null) return false;
        int weapon = Inv.find(i -> i.is(ItemTags.SWORDS));
        if (weapon < 0) weapon = Inv.find(i -> i.is(ItemTags.AXES));
        if (weapon >= 0) Inv.hold(weapon);
        status = "Guarding against " + mob.getName().getString();
        boolean creeper = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).getPath().equals("creeper");
        boolean aimed = look(mob.position().add(0, mob.getBbHeight() * 0.6, 0));
        if (creeper && retreat > 0) {
            if (World.floor(feet().relative(player.getDirection().getOpposite()).below())) {
                mc.options.keyDown.setDown(true);
                backing = true;
            }
        } else if (aimed && player.getEyePosition().distanceTo(mob.getBoundingBox().getCenter()) <= 3
                && player.getAttackStrengthScale(0.5f) >= 0.95f) {
            mc.gameMode.attack(player, mob);
            player.swing(InteractionHand.MAIN_HAND);
            if (creeper) retreat = 25;
        }
        return true;
    }

    private boolean fight() {
        if (retreat > 0) retreat--;
        if (!Config.data.fight || player.getHealth() <= Config.data.stopHealth + 2) return false;
        Entity mob = null;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.distanceTo(player) < 6 && dangerous(e)
                    && (mob == null || e.distanceTo(player) < mob.distanceTo(player))) mob = e;
        }
        if (mob == null) return false;
        if (player.containerMenu != player.inventoryMenu) player.closeContainer();
        path = null;
        eating = 0;
        int weapon = Inv.find(i -> i.is(ItemTags.SWORDS));
        if (weapon < 0) weapon = Inv.find(i -> i.is(ItemTags.AXES));
        if (weapon >= 0) Inv.hold(weapon);
        status = "Fighting " + mob.getName().getString();
        boolean creeper = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).getPath().equals("creeper");
        boolean aimed = look(mob.position().add(0, mob.getBbHeight() * 0.6, 0));
        double distance = player.getEyePosition().distanceTo(mob.getBoundingBox().getCenter());
        if (creeper && retreat > 0) {
            // Hit and run: back away, but not off a ledge.
            var back = player.getDirection().getOpposite();
            if (World.floor(feet().relative(back).below())) mc.options.keyDown.setDown(true);
            return true;
        }
        if (distance > 3) {
            if (aimed && World.floor(feet().relative(player.getDirection()).below())) mc.options.keyUp.setDown(true);
        } else if (aimed && player.getAttackStrengthScale(0.5f) >= 0.95f) {
            mc.gameMode.attack(player, mob);
            player.swing(InteractionHand.MAIN_HAND);
            if (creeper) retreat = 25;
        }
        return true;
    }

    private boolean flee() {
        if (!Config.data.flee) return false;
        if (fleeCooldown > 0) fleeCooldown--;
        Entity threat = null;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (dangerous(e) && (threat == null || e.distanceTo(player) < threat.distanceTo(player))) threat = e;
        }
        if (threat != null && fleeing == 0) {
            resetPath();
            if (player.containerMenu != player.inventoryMenu) player.closeContainer();
            eating = 0;
        }
        if (threat != null) fleeing = 60;
        if (fleeing == 0) return false;
        if (--fleeing == 0) { resetPath(); return false; }
        status = "Running from a mob!";
        if ((path == null || path.isEmpty()) && threat != null && fleeCooldown == 0) {
            BlockPos from = threat.blockPosition(), here = feet();
            BlockPos away = here.offset(Integer.signum(here.getX() - from.getX()) * 16, 0,
                    Integer.signum(here.getZ() - from.getZ()) * 16);
            path = PathFinder.find(here, away, p -> p.distSqr(from) > 196, false, false);
            fleeCooldown = 15;
            if (path == null) Config.say("No clear way out, running anyway");
        }
        if (path == null && threat != null) {
            // No known route: head straight away and jump.
            turn((float) Math.toDegrees(Math.atan2(player.getZ() - threat.getZ(), player.getX() - threat.getX())) - 90, 10);
            mc.options.keyUp.setDown(true);
            mc.options.keyJump.setDown(true);
        }
        mc.options.keySprint.setDown(true);
        follow();
        return true;
    }

    private boolean eat() {
        if (!Config.data.eat || player.containerMenu != player.inventoryMenu) return false;
        if (eating > 0) {
            eating--;
            // Server lag: keep holding until the bite is finished.
            if (eating == 0 && player.isUsingItem()) eating = 5;
            status = "Eating";
            mc.options.keyUse.setDown(true);
            return true;
        }
        int food = player.getFoodData().getFoodLevel();
        boolean hurt = player.getHealth() < player.getMaxHealth() - 4;
        if (food >= 20 || (food > 14 && !hurt)) return false;
        int slot = Inv.findFood();
        if (slot < 0) {
            if (food <= 6 && !warnedFood) { warnedFood = true; Config.say("Out of food!"); }
            return false;
        }
        Inv.hold(slot);
        turn(player.getYRot(), -30);
        mc.options.keyUse.setDown(true);
        mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        eating = 34;
        return true;
    }

    private BlockPos feet() {
        return BlockPos.containing(player.getX(), player.getY() + 0.2, player.getZ());
    }

    private boolean inReach(BlockPos p) {
        return player.getEyePosition().distanceTo(World.aim(p)) <= REACH;
    }

    /** Turns a bit each tick. True once roughly aimed. */
    private boolean turn(float yaw, float pitch) {
        float dy = Mth.wrapDegrees(yaw - player.getYRot()), dp = pitch - player.getXRot();
        player.setYRot(player.getYRot() + ease(dy));
        player.setXRot(player.getXRot() + ease(dp));
        return Math.abs(dy) < 20 && Math.abs(dp) < 20;
    }

    /** Fast at first, slowing down near the target. */
    private static float ease(float d) {
        return Math.abs(d) < 2 ? d : Mth.clamp(d * 0.4f, -28f, 28f);
    }

    private boolean look(Vec3 to) {
        Vec3 d = to.subtract(player.getEyePosition());
        return turn((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90,
                (float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
    }

    /** Breaks one block, clearing whatever is in front of it first. */
    private boolean breakBlock(BlockPos p) {
        // Mining in mid air is very slow and keeps resetting, so land first.
        if (!player.onGround() && !player.isInWater() && !World.climbable(feet())) return true;
        BlockPos seen = World.sight(player.getEyePosition(), p);
        if (Config.data.mode != Config.Mode.FARM && !seen.equals(p) && World.breakable(seen)) p = seen;
        if (!p.equals(breaking)) stuck = 0;
        BlockState s = World.state(p);
        if (!Inv.holdTool(s)) { stop("No usable tool for " + s.getBlock().getName().getString()); return false; }
        status = "Breaking " + s.getBlock().getName().getString();
        if (!look(World.aim(p))) return true;
        Direction face = Direction.getApproximateNearest(player.getEyePosition().subtract(Vec3.atCenterOf(p)));
        mining = true;
        breaking = p;
        mc.gameMode.continueDestroyBlock(p, face);
        player.swing(InteractionHand.MAIN_HAND);
        if (World.state(p).isAir() && (Config.data.mode != Config.Mode.GATHER || p.equals(target))) done++;
        // Very hard or protected blocks: give up after 20 seconds.
        if (++stuck > 400) { skipped.add(p); resetPath(); }
        return true;
    }

    /** Gives up on a mining target after about 10 seconds without getting anywhere. */
    private boolean watchdog() {
        boolean mines = Config.data.mode == Config.Mode.MINE || Config.data.mode == Config.Mode.GATHER;
        if (!mines || target == null) { watched = null; return false; }
        double distance = feet().distSqr(target);
        // Long trips, a new target, a broken block or getting closer all count as progress.
        if (!target.equals(watched) || done != watchDone || distance < watchBest - 0.5 || distance > 32 * 32) {
            watched = target;
            watchDone = done;
            watchBest = distance;
            watchTicks = 0;
            return false;
        }
        // Hard blocks get the time they really need on top.
        float perTick = World.state(target).getDestroyProgress(player, mc.level, target);
        int limit = 200 + (perTick > 0 ? Math.min(600, (int) (1 / perTick)) : 0);
        if (++watchTicks <= limit) return false;
        Config.say("Cannot break " + target.toShortString() + ", moving on");
        skipped.add(target);
        mc.gameMode.stopDestroyBlock();
        resetPath();
        watched = null;
        return true;
    }

    /**
     * Clears everything reachable from here before walking: the top layer, plus up to two layers
     * below it as long as they are not under our feet. Prefers blocks we barely need to turn to.
     */
    private BlockPos reachableFrom(int top) {
        BlockPos here = feet(), best = null;
        Vec3 eye = player.getEyePosition(), view = player.getViewVector(1);
        double bestScore = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.betweenClosed(here.offset(-4, -1, -4), here.offset(4, 5, 4))) {
            if (p.getY() > top || p.getY() < top - 2 || (p.getY() < here.getY() && p.getY() != top)) continue;
            if (p.equals(here.below()) || skipped.contains(p) || !World.breakable(p) || !inReach(p)) continue;
            Vec3 to = World.aim(p).subtract(eye);
            double score = to.length() + 2 * (1 - view.dot(to.normalize()));
            if (score < bestScore && World.sight(eye, p).equals(p)) {
                bestScore = score;
                best = p.immutable();
            }
        }
        return best;
    }

    private void mine() {
        if (target == null || World.state(target).isAir() || !World.breakable(target)) {
            resetPath();
            if (collectDrops()) return;
            target = nextBlock();
            if (target == null && !retried && !skipped.isEmpty()) {
                // One more try: mining around them may have opened a way.
                retried = true;
                skipped.clear();
                target = nextBlock();
            }
            if (target != null) {
                BlockPos near = reachableFrom(target.getY());
                if (near != null) target = near;
            }
            if (target == null) {
                if (!Config.data.chests.isEmpty() && !Inv.toDeposit().isEmpty()) { depositing = true; return; }
                stop("Area finished");
                return;
            }
        }
        reachAndBreak();
    }

    private void reachAndBreak() {
        boolean underMe = target.equals(feet().below());
        if (inReach(target) && (!underMe || World.floor(target.below()))) {
            BlockPos seen = World.sight(player.getEyePosition(), target);
            if (seen.equals(target) || World.breakable(seen)) {
                path = null;
                breakBlock(target);
                return;
            }
        }
        BlockPos goalBlock = target;
        walk(goalBlock, p -> p.getCenter().add(0, 1.1, 0).distanceTo(Vec3.atCenterOf(goalBlock)) <= 3.8
                && !p.below().equals(goalBlock), Config.data.digThrough);
    }

    private boolean wanted(BlockPos p) {
        String id = BuiltInRegistries.BLOCK.getKey(World.state(p).getBlock()).toString();
        String want = Config.data.gather;
        return id.equals(want) || id.equals(want.replace(":", ":deepslate_"));
    }

    private void gather() {
        if (done >= Config.data.amount) {
            if (collectDrops()) return;
            finishing = true;
            depositing = true;
            resetPath();
            return;
        }
        if (target == null || !wanted(target) || !World.breakable(target)) {
            resetPath();
            if (collectDrops()) return;
            // Search the selected area, or 24 blocks around the start point.
            boolean area = Config.data.a != null && Config.data.b != null;
            BlockPos min = area ? Config.min() : origin.offset(-24, -16, -24);
            BlockPos max = area ? Config.max() : origin.offset(24, 16, 24);
            double nearest = Double.MAX_VALUE;
            for (BlockPos p : BlockPos.betweenClosed(min, max)) {
                double d = p.distSqr(feet());
                if (d < nearest && !skipped.contains(p) && wanted(p) && World.breakable(p)) {
                    nearest = d;
                    target = p.immutable();
                }
            }
            if (target == null) {
                Config.say("No more of that block nearby, bringing back what I have");
                done = Config.data.amount;
                return;
            }
        }
        reachAndBreak();
    }

    /** Highest layer first, nearest block within it. */
    private BlockPos nextBlock() {
        BlockPos min = Config.min(), max = Config.max(), here = feet();
        for (int y = max.getY(); y >= min.getY(); y--) {
            BlockPos found = null;
            double nearest = Double.MAX_VALUE;
            for (BlockPos p : BlockPos.betweenClosed(min.getX(), y, min.getZ(), max.getX(), y, max.getZ())) {
                double d = p.distSqr(here);
                if (d < nearest && !skipped.contains(p) && World.breakable(p)) {
                    nearest = d;
                    found = p.immutable();
                }
            }
            if (found != null) return found;
        }
        return null;
    }

    /** Nearest item first. A failed item is retried later instead of being forgotten. */
    private boolean collectDrops() {
        if (!Config.data.collect || Inv.freeSlots() == 0) return false;
        boolean area = Config.data.a != null && Config.data.b != null;
        BlockPos min = area ? Config.min().offset(0, -1, 0) : origin.offset(-27, -19, -27);
        BlockPos max = area ? Config.max().offset(0, 2, 0) : origin.offset(27, 19, 27);
        List<ItemEntity> drops = new ArrayList<>();
        for (var e : mc.level.entitiesForRendering()) {
            if (!(e instanceof ItemEntity drop) || skippedDrops.getOrDefault(e.getId(), 0) > player.tickCount) continue;
            if (Config.data.tossSeeds && Config.data.mode == Config.Mode.FARM && drop.getItem().is(Items.WHEAT_SEEDS)
                    && Inv.find(i -> i.is(Items.WHEAT_SEEDS)) >= 0) continue;
            BlockPos p = BlockPos.containing(e.getX(), e.getY() + 0.2, e.getZ());
            if (p.getX() < min.getX() || p.getX() > max.getX() || p.getY() < min.getY() || p.getY() > max.getY()
                    || p.getZ() < min.getZ() || p.getZ() > max.getZ() || e.distanceTo(player) > 32) continue;
            if (Config.data.layers && Config.data.mode == Config.Mode.FARM && farmLayer != NO_LAYER
                    && Math.abs(p.getY() - farmLayer) > 1) continue;
            drops.add(drop);
        }
        drops.sort(Comparator.comparingDouble(e -> e.distanceTo(player)));
        for (ItemEntity drop : drops) {
            double dx = drop.getX() - player.getX(), dz = drop.getZ() - player.getZ();
            double flat = Math.hypot(dx, dz);
            BlockPos p = BlockPos.containing(drop.getX(), drop.getY() + 0.2, drop.getZ());
            boolean close = flat < 1.6 && Math.abs(drop.getY() - player.getY()) < 1.2;
            if (!close) {
                path = PathFinder.find(feet(), p, p::equals, false, false);
                if (path == null) { skippedDrops.put(drop.getId(), player.tickCount + 100); continue; }
            }
            if (drop.getId() != dropId) { dropId = drop.getId(); dropTicks = 0; }
            if (++dropTicks > 200 || (close && dropTicks > 60 && flat < 0.5)) {
                skippedDrops.put(drop.getId(), player.tickCount + 200);
                continue;
            }
            status = "Picking up items";
            if (close) {
                // Step right onto the item. It may still have its short pickup delay.
                path = null;
                if (flat > 0.25 && turn((float) Math.toDegrees(Math.atan2(dz, dx)) - 90, 30)
                        && World.floor(feet().relative(player.getDirection()).below())) {
                    mc.options.keyUp.setDown(true);
                }
            } else {
                follow();
            }
            return true;
        }
        return false;
    }

    private void walk(BlockPos aim, java.util.function.Predicate<BlockPos> goal, boolean dig) {
        if (path == null || path.isEmpty()) {
            boolean pillar = (Config.data.mode == Config.Mode.MINE || Config.data.mode == Config.Mode.GATHER) && Config.data.pillar
                    && Inv.find(s -> Inv.THROWAWAY.contains(s.getItem())) >= 0;
            if (feet().distSqr(aim) > 32 * 32) {
                // Far away: go in stages, walking if possible so the landscape stays intact.
                path = PathFinder.find(feet(), aim, goal, false, false, true);
                if (path == null) path = PathFinder.find(feet(), aim, goal, dig, pillar, true);
            } else {
                path = PathFinder.find(feet(), aim, goal, dig, pillar);
            }
            if (path == null || path.isEmpty()) {
                if (depositing) { triedChests.add(aim); resetPath(); wait = 2; return; }
                skipped.add(aim);
                resetPath();
                wait = 2;
                return;
            }
        }
        status = depositing ? "Going to chest" : "Walking to target";
        follow();
    }

    private void follow() {
        if (path == null || path.isEmpty()) return;
        BlockPos here = feet();
        // Skip corners when we can walk straight there.
        while (player.onGround() && path.size() > 1 && straight(path.get(1))) path.removeFirst();
        BlockPos next = path.getFirst();
        double dx = next.getX() + 0.5 - player.getX(), dz = next.getZ() + 0.5 - player.getZ();
        double flat = Math.hypot(dx, dz);
        if (flat < 0.3 && here.getY() == next.getY() && (player.onGround() || player.onClimbable())) {
            path.removeFirst();
            stuck = 0;
            follow();
            return;
        }
        // Clear the way.
        List<BlockPos> space = new ArrayList<>();
        if (next.getY() > here.getY()) space.add(here.above(2));
        space.add(next.above());
        if (next.getY() < here.getY()) space.add(next.above(2));
        space.add(next);
        for (BlockPos s : space) {
            if (!World.passable(s)) {
                if (World.breakable(s) && inReach(s)) breakBlock(s);
                else path = null;
                return;
            }
        }
        if (++stuck > 80) {
            if (++fails > 3 && target != null) { skipped.add(target); resetPath(); }
            path = null;
            stuck = 0;
            return;
        }
        boolean sameColumn = next.getX() == here.getX() && next.getZ() == here.getZ();
        boolean ladder = World.climbable(here) || World.climbable(next);
        if (sameColumn && ladder && next.getY() > here.getY()) {
            mc.options.keyJump.setDown(true);
            return;
        }
        // Keep pillaring while in the air: feet() reaches the target height before the block is placed.
        if (sameColumn && !ladder && next.getY() >= here.getY() && !World.floor(next.below())) {
            pillarUp(next);
            return;
        }
        if (flat > 0.15) {
            float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90;
            float off = Math.abs(Mth.wrapDegrees(yaw - player.getYRot()));
            turn(yaw, 15);
            // Turn first on sharp corners so we do not walk off edges.
            if (off < 45) mc.options.keyUp.setDown(true);
            if (off < 15 && path.size() > 6 && next.getY() == here.getY()) mc.options.keySprint.setDown(true);
        }
        if (next.getY() > here.getY() && flat < 1.6) mc.options.keyJump.setDown(true);
    }

    /** True if the player's whole width has floor and room all the way to the node. */
    private boolean straight(BlockPos to) {
        BlockPos here = feet();
        if (to.getY() != here.getY()) return false;
        double dx = to.getX() + 0.5 - player.getX(), dz = to.getZ() + 0.5 - player.getZ();
        double len = Math.hypot(dx, dz);
        if (len > 12) return false;
        for (double t = 0; t <= len; t += 0.25) {
            double x = player.getX() + dx * t / Math.max(len, 0.01), z = player.getZ() + dz * t / Math.max(len, 0.01);
            for (int ox = -1; ox <= 1; ox += 2) {
                for (int oz = -1; oz <= 1; oz += 2) {
                    BlockPos p = BlockPos.containing(x + ox * 0.32, here.getY(), z + oz * 0.32);
                    if (!World.floor(p.below()) || !World.passable(p) || !World.passable(p.above())) return false;
                }
            }
        }
        return true;
    }

    private void pillarUp(BlockPos next) {
        int slot = Inv.find(s -> Inv.THROWAWAY.contains(s.getItem()));
        if (slot < 0) { path = null; return; }
        Inv.hold(slot);
        turn(player.getYRot(), 90);
        mc.options.keyJump.setDown(true);
        BlockPos place = next.below();
        if (player.getY() >= next.getY() + 0.01 && World.passable(place)) {
            BlockPos support = place.below();
            var hit = new BlockHitResult(Vec3.atCenterOf(support).add(0, 0.5, 0), Direction.UP, support, false);
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        }
    }

    private static Item seedFor(Block b) {
        if (b == Blocks.WHEAT) return Items.WHEAT_SEEDS;
        if (b == Blocks.CARROTS) return Items.CARROT;
        if (b == Blocks.POTATOES) return Items.POTATO;
        if (b == Blocks.BEETROOTS) return Items.BEETROOT_SEEDS;
        if (b == Blocks.NETHER_WART) return Items.NETHER_WART;
        return null;
    }

    private static boolean ripe(BlockState s) {
        if (s.getBlock() instanceof CropBlock crop) return crop.isMaxAge(s);
        if (s.is(Blocks.NETHER_WART)) return s.getValue(NetherWartBlock.AGE) == 3;
        if (Config.data.crops.containsKey(s.toString())) return true;
        // Modded crops with an "age" value.
        if (BuiltInRegistries.BLOCK.getKey(s.getBlock()).getNamespace().equals("minecraft")) return false;
        for (var prop : s.getProperties()) {
            if (prop instanceof IntegerProperty age && age.getName().equals("age")) {
                return s.getValue(age).equals(Collections.max(age.getPossibleValues()));
            }
        }
        return false;
    }

    private boolean supported(BlockPos p) {
        for (Direction d : Direction.values()) {
            if (!World.state(p.relative(d)).canBeReplaced()) return true;
        }
        return false;
    }

    /** Lowest layer first, nearest spot within it. */
    private BlockPos nextGap() {
        BlockPos min = Config.min(), max = Config.max(), here = feet();
        for (int y = min.getY(); y <= max.getY(); y++) {
            BlockPos found = null;
            double nearest = Double.MAX_VALUE;
            for (BlockPos p : BlockPos.betweenClosed(min.getX(), y, min.getZ(), max.getX(), y, max.getZ())) {
                double d = p.distSqr(here);
                if (d < nearest && World.state(p).canBeReplaced() && !skipped.contains(p)
                        && blockedSpots.getOrDefault(p, 0) <= player.tickCount && supported(p)) {
                    nearest = d;
                    found = p.immutable();
                }
            }
            if (found != null) return found;
        }
        return null;
    }

    private void fill() {
        if (target == null || !World.state(target).canBeReplaced()) {
            if (target != null && !World.state(target).canBeReplaced()) done++;
            resetPath();
            planting = null;
            target = nextGap();
            if (target == null) {
                int left = Config.fillNeeded();
                stop(left == 0 ? "Area filled" : "Could not reach " + left + " spots");
                return;
            }
        }
        int slot = Inv.find(Config::isFillItem);
        if (slot < 0) { stop("Out of blocks, still need " + Config.fillNeeded()); return; }
        BlockPos spot = target;
        boolean inside = player.getBoundingBox().intersects(new AABB(spot));
        if (!inside && player.getEyePosition().distanceTo(Vec3.atCenterOf(spot)) <= REACH) {
            for (Direction d : Direction.values()) {
                BlockPos side = spot.relative(d);
                if (World.state(side).canBeReplaced()) continue;
                Direction face = d.getOpposite();
                Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
                Vec3 point = Vec3.atCenterOf(side).add(normal.scale(0.5));
                // Only faces we can actually see.
                if (player.getEyePosition().subtract(point).dot(normal) <= 0) continue;
                path = null;
                if (!spot.equals(planting)) {
                    planting = spot;
                    plantSince = player.tickCount;
                } else if (player.tickCount - plantSince > 100) {
                    blockedSpots.put(spot, player.tickCount + 1200);
                    target = null;
                    return;
                }
                Inv.hold(slot);
                status = "Filling, " + Config.fillHave() + " blocks left";
                if (!look(point)) return;
                mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(point, face, side, false));
                player.swing(InteractionHand.MAIN_HAND);
                wait = 3;
                return;
            }
        }
        // Move somewhere that reaches the spot without standing in it.
        walk(spot, p -> !p.equals(spot) && !p.above().equals(spot)
                && p.getCenter().add(0, 1.1, 0).distanceTo(Vec3.atCenterOf(spot)) <= 3.8
                && (p.getY() > spot.getY() || p.distSqr(spot) > 1), false);
    }

    private static Item emptySeed() {
        Item[] choices = {Items.WHEAT_SEEDS, Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO, Items.BEETROOT_SEEDS};
        return choices[Math.floorMod(Config.data.plant, choices.length)];
    }

    private static boolean emptyFarmland(BlockPos p) {
        return World.state(p).isAir() && World.state(p.below()).is(Blocks.FARMLAND);
    }

    /** When the field is fully planted, throws away wheat seeds above one stack. */
    private boolean tossSeeds() {
        if (!Config.data.tossSeeds || Config.data.mode != Config.Mode.FARM
                || player.containerMenu != player.inventoryMenu) return false;
        int first = Inv.find(i -> i.is(Items.WHEAT_SEEDS));
        int extra = -1;
        for (int i = first + 1; first >= 0 && i < 36; i++) {
            if (Inv.get(i).is(Items.WHEAT_SEEDS)) { extra = i; break; }
        }
        if (extra < 0) return false;
        for (BlockPos p : BlockPos.betweenClosed(Config.min(), Config.max().above())) {
            if (!skipped.contains(p) && blockedSpots.getOrDefault(p, 0) <= player.tickCount
                    && emptyFarmland(p)) return false;
        }
        status = "Throwing away extra seeds";
        mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, extra < 9 ? 36 + extra : extra,
                1, ContainerInput.THROW, player);
        wait = 5;
        return true;
    }

    private void updateLayerInfo() {
        BlockPos min = Config.min(), max = Config.max().above();
        StringBuilder out = new StringBuilder();
        int number = 1;
        for (int y = max.getY(); y >= min.getY(); y--) {
            int count = 0;
            boolean field = false;
            for (BlockPos p : BlockPos.betweenClosed(min.getX(), y, min.getZ(), max.getX(), y, max.getZ())) {
                if (ripe(World.state(p))) count++;
                if (World.state(p.below()).is(Blocks.FARMLAND)) field = true;
            }
            if (field || count > 0) {
                out.append(out.length() == 0 ? "" : "  |  ").append('F').append(number++).append(": ")
                        .append(count).append('/').append(Math.max(1, Config.data.minRipe));
            }
        }
        layerInfo = out.toString();
    }

    private void farm() {
        if (!Config.data.layers) layerInfo = "";
        else if (player.tickCount % 20 == 0 || layerInfo.isEmpty()) updateLayerInfo();
        replant.keySet().removeIf(p -> !World.state(p).isAir() && seedFor(World.state(p).getBlock()) != null
                && !ripe(World.state(p)));
        // Wait until enough crops are ripe, then harvest all of them.
        int ripeCount = 0;
        if (!harvesting && !Config.data.layers) {
            for (BlockPos p : BlockPos.betweenClosed(Config.min(), Config.max().above())) {
                if (!skipped.contains(p) && ripe(World.state(p))) ripeCount++;
            }
            harvesting = ripeCount >= Math.max(1, Config.data.minRipe);
        }
        replantCustom.keySet().removeIf(p -> !World.state(p).isAir() && !ripe(World.state(p)));
        if (target == null || !farmWork(target)) {
            resetPath();
            if (collectDrops()) return;
            target = null;
            double nearest = Double.MAX_VALUE;
            if (Config.data.layers) farmLayer = chooseLayer();
            for (BlockPos p : BlockPos.betweenClosed(Config.min(), Config.max().above())) {
                if (Config.data.layers && p.getY() != farmLayer) continue;
                double d = p.distSqr(feet());
                if (d < nearest && !skipped.contains(p) && farmWork(p)) {
                    nearest = d;
                    target = p.immutable();
                }
            }
            if (target == null) {
                status = harvesting ? "Waiting for crops to grow"
                        : "Ripe: " + (Config.data.layers ? bestRipe : ripeCount) + "/" + Math.max(1, Config.data.minRipe);
                harvesting = false;
                wait = 40;
                if (!Config.data.chests.isEmpty() && Inv.toDeposit().size() >= 1) depositing = true;
                return;
            }
        }
        if (!inReach(target)) {
            BlockPos goalBlock = target;
            walk(goalBlock, p -> p.getCenter().add(0, 1.1, 0).distanceTo(Vec3.atBottomCenterOf(goalBlock)) <= 3.5,
                    false);
            return;
        }
        path = null;
        BlockState s = World.state(target);
        if (ripe(s)) {
            planting = null;
            if (Config.data.replant) {
                String learned = Config.data.crops.get(s.toString());
                Item seed = seedFor(s.getBlock());
                if (learned != null) replantCustom.put(target, s.toString());
                else replant.put(target, seed != null ? seed : s.getBlock().asItem());
            }
            breakBlock(target);
        } else {
            Item seed = replant.getOrDefault(target, emptySeed());
            // Give up on a spot after 5 seconds and take the next nearest one.
            if (!target.equals(planting)) {
                planting = target;
                plantSince = player.tickCount;
            } else if (player.tickCount - plantSince > 100) {
                blockedSpots.put(target, player.tickCount + 1200);
                planting = null;
                resetPath();
                return;
            }
            String custom = Config.data.crops.get(replantCustom.get(target));
            Inv.hold(Inv.find(i -> custom != null ? Config.itemKey(i).equals(custom) : i.is(seed)));
            BlockPos soil = target.below();
            Vec3 top = Vec3.atCenterOf(soil).add(0, 0.45, 0);
            if (!look(top)) return;
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(top, Direction.UP, soil, false));
            status = "Replanting";
            wait = 4;
        }
    }

    /** Each height is its own field with its own ripe count. Takes the next one that has work. */
    private int chooseLayer() {
        BlockPos min = Config.min(), max = Config.max().above();
        int height = max.getY() - min.getY() + 1;
        int start = farmLayer < min.getY() || farmLayer > max.getY() ? max.getY() : farmLayer;
        boolean wasHarvesting = harvesting;
        bestRipe = 0;
        for (int k = 0; k < height; k++) {
            int y = min.getY() + Math.floorMod(start - min.getY() - k, height);
            int count = 0;
            for (BlockPos p : BlockPos.betweenClosed(min.getX(), y, min.getZ(), max.getX(), y, max.getZ())) {
                if (!skipped.contains(p) && ripe(World.state(p))) count++;
            }
            bestRipe = Math.max(bestRipe, count);
            // A field we already started is finished even if fewer than the minimum remain.
            harvesting = (wasHarvesting && y == farmLayer) || count >= Math.max(1, Config.data.minRipe);
            for (BlockPos p : BlockPos.betweenClosed(min.getX(), y, min.getZ(), max.getX(), y, max.getZ())) {
                if (!skipped.contains(p) && farmWork(p)) return y;
            }
        }
        harvesting = false;
        return NO_LAYER;
    }

    private boolean farmWork(BlockPos p) {
        BlockState s = World.state(p);
        if (ripe(s)) return harvesting;
        if (blockedSpots.getOrDefault(p, 0) > player.tickCount) return false;
        String custom = Config.data.crops.get(replantCustom.get(p));
        if (custom != null) return s.isAir() && Inv.find(i -> Config.itemKey(i).equals(custom)) >= 0;
        Item seed = replant.get(p);
        if (seed == null && (Config.data.plant > 0 || Config.data.tossSeeds) && emptyFarmland(p)) seed = emptySeed();
        Item needed = seed;
        return needed != null && s.isAir() && Inv.find(i -> i.is(needed)) >= 0;
    }

    private void deposit() {
        var menu = player.containerMenu;
        if (menu != player.inventoryMenu) {
            Set<Integer> wanted = Inv.toDeposit();
            for (Slot slot : menu.slots) {
                if (slot.container != player.getInventory() || !wanted.contains(slot.getContainerSlot())) continue;
                // Skip stacks the chest has no room for.
                boolean room = menu.slots.stream().anyMatch(c -> c.container != player.getInventory()
                        && (!c.hasItem() || (c.getItem().getItem() == slot.getItem().getItem()
                        && c.getItem().getCount() < c.getItem().getMaxStackSize())));
                if (!room) continue;
                status = "Storing items";
                mc.gameMode.handleContainerInput(menu.containerId, slot.index, 0, ContainerInput.QUICK_MOVE, player);
                wait = 3;
                return;
            }
            player.closeContainer();
            resetPath();
            // Still holding items: this chest is full, so try the next one.
            if (!Inv.toDeposit().isEmpty()) { triedChests.add(openChest); wait = 5; return; }
            depositing = false;
            triedChests.clear();
            if (finishing) stop("Brought it back");
            return;
        }
        BlockPos chest = Config.data.chests.stream().map(Config::pos).filter(c -> !triedChests.contains(c))
                .min(Comparator.comparingDouble(c -> c.distSqr(feet()))).orElse(null);
        if (chest == null) { stop("All chests are full or unreachable"); return; }
        openChest = chest;
        if (inReach(chest)) {
            // Use the real point and face we can see, servers reject faked ones.
            var hit = mc.level.clip(new ClipContext(player.getEyePosition(), World.aim(chest),
                    ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            if (hit.getBlockPos().equals(chest)) {
                path = null;
                if (!look(hit.getLocation())) return;
                status = "Opening chest";
                mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
                wait = 30;
                if (++stuck > 6) { triedChests.add(chest); resetPath(); }
                return;
            }
        }
        BlockPos goalChest = chest;
        walk(goalChest, p -> {
            Vec3 eye = p.getCenter().add(0, 1.1, 0);
            return eye.distanceTo(World.aim(chest)) <= 3.8 && World.sight(eye, chest).equals(chest);
        }, Config.data.digThrough);
    }
}
