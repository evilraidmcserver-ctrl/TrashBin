package me.apoy.trash;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * TrashBin 1.1.1
 * - 收集自然消失（DESPAWN）與插件清除（PLUGIN）的掉落物，不收 DISCARD。PLUGIN 是
 *   ClearLag 清掉落物的 cause，也是本插件原用途，必須收；已知取捨是其他插件以 PLUGIN
 *   移除的物品也可能在垃圾桶重現，換取 ClearLag 收集功能正常運作
 * - 每批物品依進桶時間逐格過期，至少保留 clear-interval-seconds（預設 300 秒）
 * - GUI 54 格：前 45 格物品、最後一行導航（上一頁／查詢／頁數／清除查詢／下一頁）
 * - 多頁儲存，上限 max-pages 頁（預設 10 頁 = 450 格）
 * - 只能拿、不能放：左鍵點擊物品領取整組到背包，右鍵領取一半
 * - 查詢：點查詢後在聊天輸入關鍵字（基岩版聊天亦可），或 /trash <關鍵字>
 */
public class TrashBinPlugin extends JavaPlugin implements Listener {

    private static final int PAGE_SIZE = 45;
    private static final int GUI_SIZE = 54;

    private long keepMillis;
    private int maxEntries;
    private final List<Entry> entries = new ArrayList<>();
    private final Map<UUID, ViewState> viewers = new HashMap<>();
    private final Set<UUID> pendingSearch = new HashSet<>();

    private static class Entry {
        ItemStack stack;
        long time;
        Entry(ItemStack stack, long time) { this.stack = stack; this.time = time; }
    }

    private static class ViewState implements InventoryHolder {
        Inventory inventory;
        int page = 0;
        String filter = "";
        final int[] slotEntries = new int[PAGE_SIZE];
        @Override public Inventory getInventory() { return inventory; }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        keepMillis = Math.max(20L, getConfig().getLong("clear-interval-seconds", 300)) * 1000L;
        int maxPages = Math.max(1, getConfig().getInt("max-pages", 10));
        maxEntries = maxPages * PAGE_SIZE;
        getServer().getPluginManager().registerEvents(this, this);
        // 每 20 秒檢查一次，只清掉進桶已滿保留時間的物品
        Bukkit.getScheduler().runTaskTimer(this, this::expireOld, 400L, 400L);
        getLogger().info("TrashBin enabled.");
    }

    // ---------- 收集 / 過期 ----------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityRemove(EntityRemoveEvent event) {
        if (!(event.getEntity() instanceof Item item)) return;
        // 收 DESPAWN（自然消失）與 PLUGIN（插件清除）：ClearLag 清掉落物走 PLUGIN，
        // 這正是 TrashBin 原本要收集的對象，只收 DESPAWN 會讓功能失效。
        // 已知取捨：無法從 cause 區分 ClearLag 與其他插件，其他插件以 PLUGIN 移除的
        // 物品（例如防複製、活動道具回收）也可能在垃圾桶重現；換取 ClearLag 收集功能。
        // DISCARD（及其他 cause，如 PICKUP/MERGE）不收。
        EntityRemoveEvent.Cause cause = event.getCause();
        if (cause != EntityRemoveEvent.Cause.DESPAWN
                && cause != EntityRemoveEvent.Cause.PLUGIN) {
            return;
        }
        ItemStack stack = item.getItemStack();
        if (stack == null || stack.getType().isAir()) return;
        collect(stack.clone());
    }

    private void collect(ItemStack stack) {
        long now = System.currentTimeMillis();
        int remaining = stack.getAmount();
        // 先併入同種未滿的格子，進桶時間更新，保證整批至少保留保留時間
        for (Entry e : entries) {
            if (remaining <= 0) break;
            if (!e.stack.isSimilar(stack)) continue;
            int room = e.stack.getMaxStackSize() - e.stack.getAmount();
            if (room <= 0) continue;
            int add = Math.min(room, remaining);
            e.stack.setAmount(e.stack.getAmount() + add);
            e.time = now;
            remaining -= add;
        }
        while (remaining > 0) {
            if (entries.size() >= maxEntries) {
                // 滿了：丟棄最舊的一格
                int oldest = 0;
                for (int i = 1; i < entries.size(); i++) {
                    if (entries.get(i).time < entries.get(oldest).time) oldest = i;
                }
                entries.remove(oldest);
            }
            ItemStack part = stack.clone();
            int amount = Math.min(part.getMaxStackSize(), remaining);
            part.setAmount(amount);
            entries.add(new Entry(part, now));
            remaining -= amount;
        }
        refreshViewers();
    }

    private void expireOld() {
        long now = System.currentTimeMillis();
        boolean removed = entries.removeIf(e -> now - e.time >= keepMillis);
        if (!removed) return;
        refreshViewers();
        if (entries.isEmpty()) {
            Bukkit.broadcastMessage(prefix() + "垃圾桶已清空。");
        }
    }

    // ---------- GUI ----------

    private List<Integer> filteredIndices(String filter) {
        List<Integer> result = new ArrayList<>();
        String kw = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < entries.size(); i++) {
            if (kw.isEmpty() || matches(entries.get(i).stack, kw)) result.add(i);
        }
        return result;
    }

    private boolean matches(ItemStack stack, String keywordLower) {
        // 顯示名稱
        ItemMeta meta = stack.getItemMeta();
        if (meta != null && meta.hasDisplayName()) {
            Component name = meta.displayName();
            if (name != null) {
                String plain = PlainTextComponentSerializer.plainText().serialize(name);
                if (plain.toLowerCase(Locale.ROOT).contains(keywordLower)) return true;
            }
        }
        // 材質英文名（diamond、iron_ingot、iron ingot 都可）
        String mat = stack.getType().name().toLowerCase(Locale.ROOT);
        if (mat.contains(keywordLower) || mat.replace('_', ' ').contains(keywordLower)) return true;
        // 常見物品中文名
        String zh = ZH_NAMES.get(stack.getType());
        return zh != null && zh.contains(keywordLower);
    }

    private void openView(Player player, int page, String filter) {
        if (!player.hasPermission("trash.use")) {
            player.sendMessage(prefix() + "你沒有使用垃圾桶的權限。");
            return;
        }
        ViewState state = viewers.computeIfAbsent(player.getUniqueId(), k -> new ViewState());
        state.page = page;
        state.filter = filter == null ? "" : filter;
        if (state.inventory == null) {
            state.inventory = Bukkit.createInventory(state, GUI_SIZE,
                    color("&8[&6垃圾桶&8] &7被清理的掉落物"));
        }
        render(state);
        player.openInventory(state.inventory);
    }

    private void render(ViewState state) {
        List<Integer> indices = filteredIndices(state.filter);
        int totalPages = Math.max(1, (indices.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (state.page >= totalPages) state.page = totalPages - 1;
        if (state.page < 0) state.page = 0;

        Inventory inv = state.inventory;
        inv.clear();
        for (int i = 0; i < PAGE_SIZE; i++) state.slotEntries[i] = -1;

        int start = state.page * PAGE_SIZE;
        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            int pos = start + slot;
            if (pos >= indices.size()) break;
            int entryIndex = indices.get(pos);
            state.slotEntries[slot] = entryIndex;
            inv.setItem(slot, entries.get(entryIndex).stack.clone());
        }

        // 最後一行導航列（45-53）
        ItemStack filler = button(Material.GRAY_STAINED_GLASS_PANE, "&7", null);
        for (int slot = 45; slot < GUI_SIZE; slot++) inv.setItem(slot, filler);

        boolean hasPrev = state.page > 0;
        boolean hasNext = state.page < totalPages - 1;
        inv.setItem(45, hasPrev
                ? button(Material.ARROW, "&6上一頁", List.of("&7第 " + state.page + " 頁"))
                : button(Material.GRAY_DYE, "&8上一頁", List.of("&7已經是第一頁")));
        inv.setItem(47, button(Material.COMPASS, "&6查詢物品",
                List.of("&7點擊後在聊天輸入關鍵字", "&7例如：鑽石、diamond、鐵")));
        List<String> pageLore = new ArrayList<>();
        pageLore.add("&7共 &6" + indices.size() + " &7格物品");
        if (!state.filter.isEmpty()) pageLore.add("&7查詢：&6" + state.filter);
        pageLore.add("&7左鍵領取整組，右鍵領取一半");
        inv.setItem(49, button(Material.BOOK,
                "&6第 " + (state.page + 1) + " / " + totalPages + " 頁", pageLore));
        inv.setItem(51, state.filter.isEmpty()
                ? button(Material.GRAY_DYE, "&8清除查詢", List.of("&7目前沒有查詢條件"))
                : button(Material.BARRIER, "&c清除查詢", List.of("&7顯示全部物品")));
        inv.setItem(53, hasNext
                ? button(Material.ARROW, "&6下一頁", List.of("&7第 " + (state.page + 2) + " 頁"))
                : button(Material.GRAY_DYE, "&8下一頁", List.of("&7已經是最後一頁")));
    }

    private ItemStack button(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(LegacyComponentSerializer.legacySection().deserialize(color(name)));
            if (lore != null && !lore.isEmpty()) {
                List<Component> lines = new ArrayList<>();
                for (String line : lore) lines.add(LegacyComponentSerializer.legacySection().deserialize(color(line)));
                meta.lore(lines);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    private void refreshViewers() {
        for (Map.Entry<UUID, ViewState> e : viewers.entrySet()) {
            Player p = Bukkit.getPlayer(e.getKey());
            if (p != null && p.getOpenInventory().getTopInventory().equals(e.getValue().inventory)) {
                render(e.getValue());
            }
        }
    }

    // ---------- 點擊（只能拿、不能放） ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof ViewState state)) return;
        if (!(event.getWhoClicked() instanceof Player player)) return;
        // 雙擊收集（COLLECT_TO_CURSOR）會跨容器掃同種物品到游標：GUI 顯示的是 clone，
        // entries 沒扣減，掃走等於無限複製。只要 top 是垃圾桶，不論點哪邊一律取消。
        if (event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            event.setCancelled(true);
            return;
        }
        if (!player.hasPermission("trash.use")) {
            event.setCancelled(true);
            player.closeInventory();
            player.sendMessage(prefix() + "你沒有使用垃圾桶的權限。");
            return;
        }
        boolean clickedTop = event.getClickedInventory() != null
                && event.getClickedInventory().equals(state.inventory);
        if (!clickedTop) {
            // 從玩家背包 Shift 點擊移入垃圾桶要擋
            if (event.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY) {
                event.setCancelled(true);
            }
            return;
        }
        // 垃圾桶內所有點擊由插件處理，禁止放入/交換
        event.setCancelled(true);
        int slot = event.getSlot();
        if (slot >= PAGE_SIZE) {
            handleNav(player, state, slot);
            return;
        }
        int entryIndex = state.slotEntries[slot];
        if (entryIndex < 0 || entryIndex >= entries.size()) return;
        Entry entry = entries.get(entryIndex);
        int take = event.isRightClick()
                ? (entry.stack.getAmount() + 1) / 2
                : entry.stack.getAmount();
        ItemStack give = entry.stack.clone();
        give.setAmount(take);
        HashMap<Integer, ItemStack> leftover = player.getInventory().addItem(give);
        int given = take;
        for (ItemStack left : leftover.values()) given -= left.getAmount();
        if (given <= 0) {
            player.sendMessage(prefix() + "背包已滿，拿不下了。");
            return;
        }
        entry.stack.setAmount(entry.stack.getAmount() - given);
        if (entry.stack.getAmount() <= 0) entries.remove(entryIndex);
        refreshViewers();
    }

    private void handleNav(Player player, ViewState state, int slot) {
        List<Integer> indices = filteredIndices(state.filter);
        int totalPages = Math.max(1, (indices.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        switch (slot) {
            case 45 -> {
                if (state.page > 0) { state.page--; render(state); }
            }
            case 53 -> {
                if (state.page < totalPages - 1) { state.page++; render(state); }
            }
            case 47 -> {
                pendingSearch.add(player.getUniqueId());
                player.closeInventory();
                player.sendMessage(prefix() + "請在聊天輸入查詢關鍵字（例如：鑽石），輸入「取消」可取消查詢。");
            }
            case 51 -> {
                if (!state.filter.isEmpty()) {
                    state.filter = "";
                    state.page = 0;
                    render(state);
                }
            }
            default -> { }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof ViewState)) return;
        for (int raw : event.getRawSlots()) {
            if (raw < GUI_SIZE) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder() instanceof ViewState state)) return;
        UUID id = event.getPlayer().getUniqueId();
        ViewState current = viewers.get(id);
        // 查詢時關閉 GUI 不移除狀態，聊天輸入後要重開
        if (current == state && !pendingSearch.contains(id)) {
            viewers.remove(id);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        viewers.remove(event.getPlayer().getUniqueId());
        pendingSearch.remove(event.getPlayer().getUniqueId());
    }

    // ---------- 查詢聊天輸入（Java / 基岩版皆可） ----------

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        if (!pendingSearch.remove(player.getUniqueId())) return;
        event.setCancelled(true);
        String keyword = event.getMessage().trim();
        Bukkit.getScheduler().runTask(this, () -> {
            if (!player.isOnline()) return;
            if (keyword.isEmpty() || keyword.equals("取消")) {
                ViewState state = viewers.get(player.getUniqueId());
                openView(player, state == null ? 0 : state.page,
                        state == null ? "" : state.filter);
                return;
            }
            if (keyword.equals("全部") || keyword.equals("清除")) {
                openView(player, 0, "");
                return;
            }
            openView(player, 0, keyword);
            int found = filteredIndices(keyword).size();
            player.sendMessage(color(prefix() + "查詢「&6" + keyword + "&7」找到 &6" + found + " &7格物品。"));
        });
    }

    // ---------- 指令 ----------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(prefix() + "只有玩家可以使用垃圾桶。");
            return true;
        }
        if (!player.hasPermission("trash.use")) {
            player.sendMessage(prefix() + "你沒有使用垃圾桶的權限。");
            return true;
        }
        if (args.length > 0) {
            String keyword = String.join(" ", args).trim();
            if (keyword.equals("全部") || keyword.equalsIgnoreCase("all")
                    || keyword.equals("清除")) {
                openView(player, 0, "");
            } else {
                openView(player, 0, keyword);
            }
            return true;
        }
        openView(player, 0, "");
        return true;
    }

    private String prefix() {
        return color("&8[&6小幫手&8] &7");
    }

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    /** 常見物品中文名，供查詢比對 */
    private static final Map<Material, String> ZH_NAMES = new HashMap<>();
    static {
        Object[][] names = {
            {Material.DIAMOND, "鑽石"}, {Material.DIAMOND_BLOCK, "鑽石磚"},
            {Material.IRON_INGOT, "鐵錠 鐵"}, {Material.IRON_BLOCK, "鐵磚"},
            {Material.GOLD_INGOT, "金錠 金"}, {Material.GOLD_BLOCK, "金磚"},
            {Material.NETHERITE_INGOT, "獄髓錠 獄髓"}, {Material.NETHERITE_SCRAP, "獄髓碎片"},
            {Material.EMERALD, "綠寶石"}, {Material.COAL, "煤炭"}, {Material.CHARCOAL, "木炭"},
            {Material.COPPER_INGOT, "銅錠 銅"}, {Material.REDSTONE, "紅石"},
            {Material.LAPIS_LAZULI, "青金石"}, {Material.QUARTZ, "石英"},
            {Material.AMETHYST_SHARD, "紫水晶碎片 紫水晶"},
            {Material.ENDER_PEARL, "終界珍珠 珍珠"}, {Material.ENDER_EYE, "終界之眼"},
            {Material.BLAZE_ROD, "烈焰桿"}, {Material.BLAZE_POWDER, "烈焰粉"},
            {Material.GHAST_TEAR, "地獄幽靈之淚"}, {Material.SLIME_BALL, "史萊姆球"},
            {Material.MAGMA_CREAM, "岩漿球"}, {Material.GUNPOWDER, "火藥"},
            {Material.TNT, "TNT 炸藥"}, {Material.OBSIDIAN, "黑曜石"},
            {Material.CRYING_OBSIDIAN, "哭泣的黑曜石"},
            {Material.NETHER_STAR, "地獄之星"}, {Material.DRAGON_EGG, "龍蛋"},
            {Material.ELYTRA, "鞘翅"}, {Material.TOTEM_OF_UNDYING, "不死圖騰 圖騰"},
            {Material.ENCHANTED_GOLDEN_APPLE, "附魔金蘋果"}, {Material.GOLDEN_APPLE, "金蘋果"},
            {Material.GOLDEN_CARROT, "金胡蘿蔔"}, {Material.APPLE, "蘋果"},
            {Material.BREAD, "麵包"}, {Material.COOKED_BEEF, "牛排 熟牛肉"},
            {Material.COOKED_PORKCHOP, "熟豬排"}, {Material.COOKED_CHICKEN, "烤雞"},
            {Material.BONE, "骨頭"}, {Material.STRING, "線"}, {Material.FEATHER, "羽毛"},
            {Material.LEATHER, "皮革"}, {Material.ROTTEN_FLESH, "腐肉"},
            {Material.SPIDER_EYE, "蜘蛛眼"}, {Material.ARROW, "箭"},
            {Material.SPECTRAL_ARROW, "光靈箭"}, {Material.BOW, "弓"},
            {Material.CROSSBOW, "弩"}, {Material.TRIDENT, "三叉戟"},
            {Material.SHIELD, "盾牌"}, {Material.FISHING_ROD, "釣竿"},
            {Material.EXPERIENCE_BOTTLE, "經驗瓶"}, {Material.BOOK, "書"},
            {Material.ENCHANTED_BOOK, "附魔書"}, {Material.PAPER, "紙"},
            {Material.NAME_TAG, "命名牌"}, {Material.SADDLE, "鞍"},
            {Material.ENDER_CHEST, "終界箱"}, {Material.SHULKER_BOX, "界伏盒"},
            {Material.BEACON, "烽火台"}, {Material.CONDUIT, "海靈核心"},
            {Material.HEART_OF_THE_SEA, "海洋之心"}, {Material.NAUTILUS_SHELL, "鸚鵡螺殼"},
            {Material.PRISMARINE_SHARD, "海磷碎片"}, {Material.PRISMARINE_CRYSTALS, "海磷晶體"},
            {Material.WITHER_SKELETON_SKULL, "凋零骷髏頭顱"},
            {Material.SKELETON_SKULL, "骷髏頭顱"}, {Material.CREEPER_HEAD, "苦力怕頭"},
            {Material.ZOMBIE_HEAD, "殭屍頭"}, {Material.DRAGON_HEAD, "龍首"},
            {Material.GOLDEN_HELMET, "金頭盔"}, {Material.IRON_HELMET, "鐵頭盔"},
            {Material.DIAMOND_HELMET, "鑽石頭盔"}, {Material.NETHERITE_HELMET, "獄髓頭盔"},
            {Material.DIAMOND_CHESTPLATE, "鑽石胸甲"}, {Material.NETHERITE_CHESTPLATE, "獄髓胸甲"},
            {Material.IRON_CHESTPLATE, "鐵胸甲"}, {Material.DIAMOND_LEGGINGS, "鑽石護腿"},
            {Material.NETHERITE_LEGGINGS, "獄髓護腿"}, {Material.DIAMOND_BOOTS, "鑽石靴子"},
            {Material.NETHERITE_BOOTS, "獄髓靴子"}, {Material.IRON_BOOTS, "鐵靴子"},
            {Material.DIAMOND_SWORD, "鑽石劍"}, {Material.NETHERITE_SWORD, "獄髓劍"},
            {Material.IRON_SWORD, "鐵劍"}, {Material.DIAMOND_PICKAXE, "鑽石鎬"},
            {Material.NETHERITE_PICKAXE, "獄髓鎬"}, {Material.IRON_PICKAXE, "鐵鎬"},
            {Material.DIAMOND_AXE, "鑽石斧"}, {Material.NETHERITE_AXE, "獄髓斧"},
            {Material.DIAMOND_SHOVEL, "鑽石鏟"}, {Material.DIAMOND_HOE, "鑽石鋤"},
            {Material.COBBLESTONE, "鵝卵石"}, {Material.STONE, "石頭"},
            {Material.DIRT, "泥土"}, {Material.SAND, "沙子"}, {Material.GRAVEL, "礫石"},
            {Material.OAK_LOG, "橡木原木 原木"}, {Material.OAK_PLANKS, "橡木木材 木材"},
            {Material.GLASS, "玻璃"}, {Material.TORCH, "火把"},
            {Material.CHEST, "箱子"}, {Material.FURNACE, "熔爐"},
            {Material.CRAFTING_TABLE, "工作台"}, {Material.ANVIL, "鐵砧"},
            {Material.ENCHANTING_TABLE, "附魔台"}, {Material.BREWING_STAND, "釀造台"},
            {Material.HOPPER, "漏斗"}, {Material.PISTON, "活塞"},
            {Material.STICKY_PISTON, "黏性活塞"}, {Material.OBSERVER, "偵測器"},
            {Material.DISPENSER, "發射器"}, {Material.DROPPER, "投擲器"},
            {Material.REDSTONE_TORCH, "紅石火把"}, {Material.REPEATER, "紅石中繼器"},
            {Material.COMPARATOR, "紅石比較器"}, {Material.LEVER, "拉桿"},
            {Material.WATER_BUCKET, "水桶"}, {Material.LAVA_BUCKET, "熔岩桶"},
            {Material.BUCKET, "鐵桶 桶"}, {Material.MILK_BUCKET, "牛奶桶"},
            {Material.WHEAT, "小麥"}, {Material.CARROT, "胡蘿蔔"},
            {Material.POTATO, "馬鈴薯"}, {Material.BEETROOT, "甜菜根"},
            {Material.SUGAR_CANE, "甘蔗"}, {Material.BAMBOO, "竹子"},
            {Material.KELP, "海帶"}, {Material.EGG, "雞蛋 蛋"},
            {Material.HONEY_BOTTLE, "蜂蜜瓶"}, {Material.HONEYCOMB, "蜂巢片"},
            {Material.FLINT, "燧石"}, {Material.CLAY_BALL, "黏土球"},
            {Material.BRICK, "紅磚"}, {Material.NETHER_BRICK, "地獄磚"},
            {Material.GLOWSTONE_DUST, "螢光石粉"}, {Material.GLOW_INK_SAC, "螢光墨囊"},
            {Material.INK_SAC, "墨囊"}, {Material.BONE_MEAL, "骨粉"},
            {Material.PHANTOM_MEMBRANE, "夜魅皮膜"}, {Material.RABBIT_HIDE, "兔子皮"},
            {Material.TURTLE_SCUTE, "海龜鱗甲"}, {Material.ARMADILLO_SCUTE, "犰狳鱗甲"},
            {Material.ECHO_SHARD, "回聲碎片"}, {Material.DISC_FRAGMENT_5, "唱片碎片"},
            {Material.MUSIC_DISC_13, "唱片"}, {Material.MUSIC_DISC_CAT, "唱片"},
            {Material.MUSIC_DISC_PIGSTEP, "唱片"}, {Material.MUSIC_DISC_OTHERSIDE, "唱片"},
            {Material.ANCIENT_DEBRIS, "遠古遺骸"}, {Material.RAW_IRON, "粗鐵"},
            {Material.RAW_GOLD, "粗金"}, {Material.RAW_COPPER, "粗銅"},
            {Material.IRON_NUGGET, "鐵粒"}, {Material.GOLD_NUGGET, "金粒"},
            {Material.FIREWORK_ROCKET, "煙火"}, {Material.FIRE_CHARGE, "火焰彈"},
            {Material.SNOWBALL, "雪球"}, {Material.ICE, "冰"}, {Material.PACKED_ICE, "冰磚"},
            {Material.BLUE_ICE, "藍冰"}, {Material.MAGMA_BLOCK, "岩漿塊"},
            {Material.SOUL_SAND, "靈魂沙"}, {Material.NETHERRACK, "地獄石"},
            {Material.END_STONE, "終界石"}, {Material.PURPUR_BLOCK, "紫珀磚"},
            {Material.CHORUS_FRUIT, "歌萊果"}, {Material.POPPED_CHORUS_FRUIT, "爆開的歌萊果"},
            {Material.SHULKER_SHELL, "界伏殼"}, {Material.DRAGON_BREATH, "龍之吐息"},
            {Material.GLASS_BOTTLE, "玻璃瓶"}, {Material.POTION, "藥水"},
            {Material.SPLASH_POTION, "飛濺藥水"}, {Material.LINGERING_POTION, "滯留藥水"},
            {Material.TIPPED_ARROW, "藥水箭"},
        };
        for (Object[] pair : names) ZH_NAMES.put((Material) pair[0], (String) pair[1]);
    }
}
