package dev.farmhand;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;

public class Config {
    public enum Mode { MINE, FARM, GATHER, FILL }

    public static class Data {
        public Mode mode = Mode.MINE;
        public int[] a, b, chest;
        public java.util.List<int[]> chests = new java.util.ArrayList<>();
        public boolean replant = true, collect = true, avoidLiquids = true, digThrough = true,
                pillar = true, eat = true, protectTools = true, outline = true, hud = true;
        public int freeSlots = 2;
        public boolean flee = true, ladders = true, fight = false;
        public String gather;
        public String fillBlock;
        public int amount = 64;
        /** Learned ripe block state -> seed (item id|name). */
        public java.util.Map<String, String> crops = new java.util.HashMap<>();
        public int stopHealth = 8;
        public String lastCrop;
        public int minRipe = 1;
        public boolean guard, tossSeeds;
        /** What to sow on empty farmland: 0 nothing, then wheat, carrot, potato, beetroot. */
        public int plant;
        public boolean layers;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("farmhand.json");
    public static Data data = new Data();

    public static void load() {
        try {
            if (Files.exists(FILE)) data = GSON.fromJson(Files.readString(FILE), Data.class);
        } catch (Exception e) {
            data = new Data();
        }
        // Keep the chest saved by the older version.
        if (data.chest != null) { data.chests.add(data.chest); data.chest = null; }
    }

    public static void save() {
        try {
            Files.writeString(FILE, GSON.toJson(data));
        } catch (Exception ignored) {
        }
    }

    static BlockPos pos(int[] p) {
        return p == null ? null : new BlockPos(p[0], p[1], p[2]);
    }

    static BlockPos min() {
        return new BlockPos(Math.min(data.a[0], data.b[0]), Math.min(data.a[1], data.b[1]), Math.min(data.a[2], data.b[2]));
    }

    static BlockPos max() {
        return new BlockPos(Math.max(data.a[0], data.b[0]), Math.max(data.a[1], data.b[1]), Math.max(data.a[2], data.b[2]));
    }

    static void setCorner(int n, BlockPos p) {
        if (p == null) { say("Look at a block first"); return; }
        int[] v = {p.getX(), p.getY(), p.getZ()};
        if (n == 1) data.a = v; else data.b = v;
        save();
        say("Corner " + n + " set: " + p.toShortString());
    }

    static void toggleChest(BlockPos p) {
        if (p == null || !Minecraft.getInstance().level.getBlockState(p).hasBlockEntity()) {
            say("Look at a chest or barrel first");
            return;
        }
        int[] v = {p.getX(), p.getY(), p.getZ()};
        boolean removed = data.chests.removeIf(c -> java.util.Arrays.equals(c, v));
        if (!removed) data.chests.add(v);
        save();
        say((removed ? "Chest removed: " : "Chest added: ") + p.toShortString() + " (" + data.chests.size() + " total)");
    }

    /** Forgets a chest that was broken (only checked close up, so other worlds are safe). */
    static void pruneChests() {
        var mc = Minecraft.getInstance();
        boolean removed = data.chests.removeIf(c -> {
            BlockPos p = pos(c);
            return mc.player.blockPosition().distSqr(p) < 100
                    && mc.level.getChunkSource().hasChunk(p.getX() >> 4, p.getZ() >> 4)
                    && !mc.level.getBlockState(p).hasBlockEntity();
        });
        if (removed) {
            save();
            say("A chest was broken, removed it from the list");
        }
    }

    static String itemKey(net.minecraft.world.item.ItemStack s) {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(s.getItem()) + "|" + s.getHoverName().getString();
    }

    /** Look at a RIPE custom crop. The seed is learned separately. */
    static void learnCrop(BlockPos p) {
        if (p == null) { say("Look at a ripe crop first"); return; }
        data.lastCrop = Minecraft.getInstance().level.getBlockState(p).toString();
        data.crops.putIfAbsent(data.lastCrop, "");
        save();
        say("Crop learned. Now hold its seed and click Learn seed");
    }

    /** Gives the held seed to the last learned crop and any crop still without one. */
    static void learnSeed() {
        var held = Minecraft.getInstance().player.getMainHandItem();
        if (held.isEmpty()) { say("Hold the seed in your hand first"); return; }
        if (data.lastCrop == null || !data.crops.containsKey(data.lastCrop)) { say("Learn the crop first"); return; }
        String key = itemKey(held);
        data.crops.put(data.lastCrop, key);
        data.crops.replaceAll((crop, seed) -> seed.isEmpty() ? key : seed);
        save();
        say("Seed learned: " + held.getHoverName().getString());
    }

    /** Uses the block in your hand, or else the block you look at. */
    static void pickFillBlock(BlockPos looked) {
        var mc = Minecraft.getInstance();
        net.minecraft.world.item.Item item = mc.player.getMainHandItem().getItem();
        if (!(item instanceof net.minecraft.world.item.BlockItem) && looked != null) {
            item = mc.level.getBlockState(looked).getBlock().asItem();
        }
        if (!(item instanceof net.minecraft.world.item.BlockItem)) { say("Hold a block or look at one"); return; }
        data.fillBlock = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).toString();
        save();
    }

    /** Spots in the selected area that still need a block. */
    static int fillNeeded() {
        if (data.a == null || data.b == null) return 0;
        BlockPos size = max().subtract(min());
        if ((size.getX() + 1L) * (size.getY() + 1L) * (size.getZ() + 1L) > 100_000) return -1;
        int n = 0;
        for (BlockPos p : BlockPos.betweenClosed(min(), max())) {
            if (Minecraft.getInstance().level.getBlockState(p).canBeReplaced()) n++;
        }
        return n;
    }

    static boolean isFillItem(net.minecraft.world.item.ItemStack s) {
        return !s.isEmpty() && net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(s.getItem()).toString()
                .equals(data.fillBlock);
    }

    static int fillHave() {
        var inv = Minecraft.getInstance().player.getInventory();
        int n = 0;
        for (int i = 0; i < 36; i++) if (isFillItem(inv.getItem(i))) n += inv.getItem(i).getCount();
        return n;
    }

    /** True if no area is selected, or p is inside it. */
    static boolean insideArea(BlockPos p) {
        if (data.a == null || data.b == null) return true;
        BlockPos lo = min(), hi = max();
        return p.getX() >= lo.getX() && p.getX() <= hi.getX() && p.getY() >= lo.getY() && p.getY() <= hi.getY()
                && p.getZ() >= lo.getZ() && p.getZ() <= hi.getZ();
    }

    static void say(String text) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.sendSystemMessage(Component.literal("[FarmHand] " + text));
    }
}
