package cn.superiormc.ultimateshop.gui.dialog;

import ai.resourcepack.dialogs.api.ClickContext;
import ai.resourcepack.dialogs.api.DialogContainer;
import ai.resourcepack.dialogs.api.DialogEngine;
import ai.resourcepack.dialogs.api.DialogEngineAPI;
import ai.resourcepack.dialogs.api.event.DialogCloseEvent;
import ai.resourcepack.dialogs.api.event.DialogOpenEvent;
import cn.superiormc.ultimateshop.UltimateShop;
import cn.superiormc.ultimateshop.api.ShopHelper;
import cn.superiormc.ultimateshop.managers.CacheManager;
import cn.superiormc.ultimateshop.managers.ConfigManager;
import cn.superiormc.ultimateshop.objects.ObjectShop;
import cn.superiormc.ultimateshop.objects.ObjectThingRun;
import cn.superiormc.ultimateshop.objects.buttons.AbstractButton;
import cn.superiormc.ultimateshop.objects.buttons.ObjectCopyItem;
import cn.superiormc.ultimateshop.objects.buttons.ObjectItem;
import cn.superiormc.ultimateshop.objects.caches.ObjectUseTimesCache;
import cn.superiormc.ultimateshop.objects.items.AbstractSingleThing;
import cn.superiormc.ultimateshop.objects.items.ItemStorage;
import cn.superiormc.ultimateshop.objects.items.ThingType;
import cn.superiormc.ultimateshop.objects.items.prices.ObjectPrices;
import cn.superiormc.ultimateshop.objects.items.prices.ObjectSinglePrice;
import cn.superiormc.ultimateshop.objects.menus.MenuSender;
import cn.superiormc.ultimateshop.objects.menus.ObjectMenu;
import cn.superiormc.ultimateshop.objects.menus.ObjectShopMenu;
import cn.superiormc.ultimateshop.utils.MathUtil;
import cn.superiormc.ultimateshop.utils.SchedulerUtil;
import cn.superiormc.ultimateshop.utils.TextUtil;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class ShopStudioDialog implements Listener {

    public static final String DIALOG_ID = "menu2:shop";
    private static final String QUANTITY_PAGE = "page_2";
    private static final int PAGE_SIZE = 20;
    private static final int CATEGORY_SIZE = 8;
    private static final Pattern UNRESOLVED_NAME = Pattern.compile("<lang:(?:[a-z0-9_.-]+\\.)+([a-z0-9_]+)>");
    private static final Pattern NAME_STYLE_TAG = Pattern.compile(
            "(?:\\\\)?<[/!]?(?:i|italic|em|b|bold|u|underlined|st|strikethrough|obf|obfuscated|reset"
                    + "|black|dark_blue|dark_green|dark_aqua|dark_red|dark_purple|gold|gray|grey|dark_gray|dark_grey"
                    + "|blue|green|aqua|red|light_purple|yellow|white|#[0-9a-f]{6}"
                    + "|color|colour|c|gradient|rainbow|transition|shadow|font)(?::[^<>]*)?>",
            Pattern.CASE_INSENSITIVE);
    private static ShopStudioDialog instance;

    private final UltimateShop plugin;
    private final DialogEngineAPI dialogs;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    private ShopStudioDialog(UltimateShop plugin) {
        this.plugin = plugin;
        this.dialogs = DialogEngine.api();
        for (int i = 0; i < PAGE_SIZE; i++) {
            registerSlot("us_product_" + i, i);
        }
        registerSlot("us_selected_product", PAGE_SIZE);
        dialogs.registerAction(plugin, "ultimateshop:shop", this::click);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public static void register(UltimateShop plugin) {
        if (DialogEngine.isEnabled()) instance = new ShopStudioDialog(plugin);
    }

    public static boolean open(Player player, ObjectShop shop, ObjectMenu menu, boolean bypass, boolean reopen) {
        return instance != null && instance.openShop(player, shop, menu, bypass, reopen);
    }

    private boolean openShop(Player player, ObjectShop shop, ObjectMenu menu, boolean bypass, boolean reopen) {
        if (!dialogs.canOpen(player, DIALOG_ID) || !dialogs.hasPage(DIALOG_ID, QUANTITY_PAGE)
                || !allowed(player, shop, bypass) || CacheManager.cacheManager.getObjectCache(player) == null) {
            return false;
        }
        if (player.isOnline() && UltimateShop.isFolia && !Bukkit.isOwnedByCurrentRegion(player)) {
            // Inventory and dialog operations must run on the player's own region on Folia.
            SchedulerUtil.runSync(player, () -> openShop(player, shop, menu, bypass, reopen));
            return true;
        }
        UUID playerId = player.getUniqueId();
        Session session = new Session(shop.getShopName(), bypass);
        player.closeInventory();
        Session previous = sessions.put(playerId, session);
        if (!dialogs.open(player, DIALOG_ID, Map.of("us_session", session.token, "us_shop", session.initialShop))) {
            if (previous == null) sessions.remove(playerId, session);
            else sessions.replace(playerId, session, previous);
            return false;
        }
        if (previous != null) closeMenu(player, previous);
        menu.doOpenAction(player, reopen);
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void onOpen(DialogOpenEvent event) {
        if (!DIALOG_ID.equals(event.getDialogId())) return;
        Player player = event.getPlayer();
        Map<String, String> values = event.values();
        Session session = session(player, values.get("us_session"));
        if (session == null) {
            event.setCancelled(true);
            return;
        }
        ObjectShop shop = ConfigManager.configManager.getShop(values.get("us_shop"));
        if (!canAccess(player, session, shop) || CacheManager.cacheManager.getObjectCache(player) == null) {
            event.setCancelled(true);
            return;
        }

        String pageId = event.getPageId();
        boolean quantity = QUANTITY_PAGE.equals(pageId) || ("studio:" + QUANTITY_PAGE).equals(pageId)
                || (pageId != null && pageId.endsWith("." + QUANTITY_PAGE));
        Catalog catalog = catalog(player, session, shop);
        List<Product> products = catalog.products();
        int pageCount = pageCount(products.size(), PAGE_SIZE);
        int page = bounded(number(values.get("us_page"), catalog.firstIndexOfOpenedShop() / PAGE_SIZE + 1), pageCount);
        List<Product> shown = slice(products, page, PAGE_SIZE);
        String group = categoryGroup(shop);
        var template = shop.getShopMenuObject().getConfig();
        var otherGroup = shopTarget(player, session, template.getConfigurationSection("buttons./.actions"));
        if (otherGroup != null && group.equals(categoryGroup(otherGroup))) otherGroup = null;
        Map<Integer, ObjectShop> categories = new LinkedHashMap<>();
        Inventory[] slots = new Inventory[PAGE_SIZE + 1];

        values.put("us_page", Integer.toString(page));
        values.put("us_page_label", page + " / " + pageCount);
        values.put("us_has_previous", Boolean.toString(page > 1));
        values.put("us_has_next", Boolean.toString(page < pageCount));
        values.put("us_category_group", group);
        values.put("us_category_switch", Boolean.toString(otherGroup != null));
        values.put("us_shop_name", label(shopTitle(catalog.first()), 26));

        for (int i = 0; i < CATEGORY_SIZE; i++) {
            var category = shopTarget(player, session, template.getConfigurationSection("buttons." + (i + 1) + ".actions"));
            if (category != null && group.equals(categoryGroup(category))) categories.put(i, category);
            values.put("us_has_category_" + i, Boolean.toString(categories.containsKey(i)));
        }
        for (int i = 0; i < PAGE_SIZE; i++) {
            Product product = i < shown.size() ? shown.get(i) : null;
            Offers offers = product == null || quantity ? Offers.NONE : offers(product.item());
            values.put("us_can_buy_" + i, Boolean.toString(offers.buy()));
            values.put("us_can_sell_all_" + i, Boolean.toString(offers.sellAll()));
            values.put("us_present_" + i, Boolean.toString(product != null));
            values.put("us_can_choose_" + i, Boolean.toString(offers.buy() || offers.sell()));
            if (product == null || quantity) continue;
            slots[i] = display(product.button().getDisplayItem(player, 1).getItemStack());
        }

        Product selected = quantity ? findProduct(products, values.get("us_selected_shop"), values.get("us_selected")) : null;
        values.put("us_valid_selection", Boolean.toString(selected != null));
        if (selected != null) {
            populateSelection(player, selected, values, slots);
        } else if (quantity) {
            values.put("us_name", "Product unavailable");
            values.put("us_amount", "0");
            values.put("us_max_amount", "0");
            values.put("us_amount_label", "Unavailable");
            putPrice(values, "buy", TradeQuote.NO_OFFER);
            putPrice(values, "sell", TradeQuote.NO_OFFER);
            putOffers(values, Offers.NONE);
        } else {
            values.remove("us_selected");
            values.remove("us_selected_shop");
            values.remove("us_amount");
        }
        session.view = new View(shop, shown, categories, selected, slots, pageCount, otherGroup, quantity);
    }

    private void populateSelection(Player player, Product product, Map<String, String> values, Inventory[] slots) {
        ObjectItem item = product.item();
        int max = maxAmount(item);
        int amount = bounded(number(values.get("us_amount"), 1), max);
        Offers offers = offers(item);
        ItemStack stack = product.button().getDisplayItem(player, 1).getItemStack();
        slots[PAGE_SIZE] = display(stack);
        String name = productName(player, item, stack);
        values.put("us_name", label(name.isBlank() ? "Product" : name, 38));
        values.put("us_amount", Integer.toString(amount));
        values.put("us_max_amount", Integer.toString(max));
        values.put("us_amount_label", amount + " / " + max);
        putPrice(values, "buy", offers.buy() ? price(player, item, true, amount) : TradeQuote.NO_OFFER);
        putPrice(values, "sell", offers.sell() ? price(player, item, false, amount) : TradeQuote.NO_OFFER);
        putOffers(values, offers);
    }

    private static void putOffers(Map<String, String> values, Offers offers) {
        values.put("us_can_buy", Boolean.toString(offers.buy()));
        values.put("us_can_sell", Boolean.toString(offers.sell()));
        values.put("us_can_sell_all", Boolean.toString(offers.sellAll()));
    }

    private void click(ClickContext context, String argument) {
        Player player = context.viewer();
        if (!DIALOG_ID.equals(context.dialogId()) || !dialogs.canOpen(player, DIALOG_ID)) return;
        Session session = session(player, context.get("us_session"));
        View view = session == null ? null : session.view;
        if (view == null || ConfigManager.configManager.getShop(view.shop().getShopName()) != view.shop()
                || !canAccess(player, session, view.shop()) || !view.shop().getShopName().equals(context.get("us_shop"))) {
            context.close();
            return;
        }

        String[] args = argument.split(" ", 2);
        int index = args.length == 2 ? number(args[1], -1) : -1;
        switch (args[0]) {
            case "previous", "next" -> {
                if (view.quantity()) return;
                int delta = args[0].equals("previous") ? -1 : 1;
                int page = bounded(number(context.get("us_page"), 1) + delta, view.pageCount());
                context.set("us_page", Integer.toString(page));
                context.refresh();
            }
            case "category-group" -> {
                if (view.quantity()) return;
                openLinkedShop(context, session, view.shop(), view.otherGroup(), 1);
            }
            case "category" -> {
                if (view.quantity()) return;
                openLinkedShop(context, session, view.shop(), view.categories().get(index), 1);
            }
            case "choose" -> {
                if (view.quantity()) return;
                Product product = visibleProduct(view, index);
                if (!canTrade(player, session, product)) {
                    context.refresh();
                    return;
                }
                Offers offers = offers(product.item());
                if (!offers.buy() && !offers.sell()) return;
                context.set("us_selected", product.item().getProduct());
                context.set("us_selected_shop", product.shop().getShopName());
                context.set("us_amount", "1");
                if (!context.page(QUANTITY_PAGE)) context.refresh();
            }
            case "amount" -> {
                if (!view.quantity() || view.selected() == null || args.length != 2) return;
                int max = maxAmount(view.selected().item());
                int delta = number(args[1], 0);
                if (!args[1].equals("max") && delta != -16 && delta != -1 && delta != 1 && delta != 16) return;
                int value = args[1].equals("max") ? max : number(context.get("us_amount"), 1) + delta;
                context.set("us_amount", Integer.toString(bounded(value, max)));
                context.refresh();
            }
            case "buy", "buy-one", "sell", "sell-all" -> {
                String action = args[0];
                boolean buyOne = action.equals("buy-one");
                if (view.quantity() ? buyOne : !buyOne && !action.equals("sell-all")) return;
                Product product = view.quantity() ? view.selected() : visibleProduct(view, index);
                if (!canTrade(player, session, product)) {
                    context.refresh();
                    return;
                }
                int amount = view.quantity() ? bounded(number(context.get("us_amount"), 1), maxAmount(product.item())) : 1;
                trade(context, product.item(), buyOne ? "buy" : action, amount);
            }
            default -> { }
        }
    }

    private void trade(ClickContext context, ObjectItem item, String action, int amount) {
        Offers available = offers(item);
        if (!(action.equals("buy") ? available.buy() : action.equals("sell") ? available.sell() : available.sellAll())) {
            context.refresh();
            return;
        }
        Player player = context.viewer();
        if (!action.equals("buy") && item.getSellPrice().empty) {
            context.close();
            item.openPriceModifierMenu(player);
            return;
        }
        item.executeClickAction(action, ClickType.LEFT, player, amount, amount);
        context.refresh();
    }

    private static Product visibleProduct(View view, int index) {
        return index >= 0 && index < view.products().size() ? view.products().get(index) : null;
    }

    private static boolean canTrade(Player player, Session session, Product product) {
        return product != null && ConfigManager.configManager.getShop(product.shop().getShopName()) == product.shop()
                && canAccess(player, session, product.shop()) && products(product.shop(), player).contains(product);
    }

    private static Product findProduct(List<Product> products, String shop, String id) {
        return products.stream()
                .filter(p -> p.shop().getShopName().equals(shop) && p.item().getProduct().equals(id))
                .findFirst().orElse(null);
    }

    private static List<Product> products(ObjectShop shop, Player player) {
        ObjectMenu menu = shop.getShopMenuObject();
        MenuSender sender = MenuSender.of(player, MenuSender.dialogPresentation(menu.getDialogLayout()));
        Map<String, Product> result = new LinkedHashMap<>();
        List<AbstractButton> buttons = new ArrayList<>(menu.getMenu(sender).values());
        if (menu instanceof ObjectShopMenu shopMenu && shopMenu.hasInventoryPagination()) {
            buttons.addAll(shopMenu.getPageProducts(sender));
        }
        for (AbstractButton button : buttons) {
            ObjectItem item = button instanceof ObjectItem direct ? direct
                    : button instanceof ObjectCopyItem copy ? copy.getTargetItem() : null;
            if (item != null && item.getShop().equals(shop.getShopName())) {
                result.putIfAbsent(item.getProduct(), new Product(shop, item, button));
            }
        }
        return new ArrayList<>(result.values());
    }

    private void openLinkedShop(ClickContext context, Session session, ObjectShop current, ObjectShop target, int page) {
        Player player = context.viewer();
        if (target == null || ConfigManager.configManager.getShop(target.getShopName()) != target
                || !canAccess(player, session, target)) {
            context.refresh();
            return;
        }
        context.set("us_shop", target.getShopName());
        context.set("us_page", Integer.toString(page));
        context.refresh();
        if (current != target && session.view.shop() == target) {
            current.getShopMenuObject().doCloseAction(player);
            target.getShopMenuObject().doOpenAction(player, false);
        }
    }

    private static Catalog catalog(Player player, Session session, ObjectShop shop) {
        List<ObjectShop> previous = new ArrayList<>();
        Set<ObjectShop> visited = new HashSet<>();
        visited.add(shop);
        for (ObjectShop cursor = linkedPage(player, session, shop, "-"); cursor != null && visited.add(cursor);
                cursor = linkedPage(player, session, cursor, "-")) {
            previous.add(cursor);
        }
        Collections.reverse(previous);
        List<Product> products = new ArrayList<>();
        for (ObjectShop source : previous) products.addAll(products(source, player));
        int offset = products.size();
        products.addAll(products(shop, player));
        for (ObjectShop cursor = linkedPage(player, session, shop, "_"); cursor != null && visited.add(cursor);
                cursor = linkedPage(player, session, cursor, "_")) {
            products.addAll(products(cursor, player));
        }
        return new Catalog(products, previous.isEmpty() ? shop : previous.get(0), offset);
    }

    private static ObjectShop linkedPage(Player player, Session session, ObjectShop shop, String button) {
        var actions = shop.getShopConfig().getConfigurationSection("buttons." + button + ".actions");
        ObjectShop target = shopTarget(player, session, actions);
        return target != null && target != shop && categoryGroup(shop).equals(categoryGroup(target)) ? target : null;
    }

    private static ObjectShop shopTarget(Player player, Session session, ConfigurationSection actions) {
        if (actions == null) return null;
        for (String key : actions.getKeys(false)) {
            if (!"shop_menu".equals(actions.getString(key + ".type"))) continue;
            ObjectShop target = ConfigManager.configManager.getShop(actions.getString(key + ".shop"));
            if (canAccess(player, session, target)) return target;
        }
        return null;
    }

    private static String categoryGroup(ObjectShop shop) {
        switch (shop.getShopMenu()) {
            case "shop_base": return "primary";
            case "shop_base_2", "shop_base_page_2": return "secondary";
            default: return "";
        }
    }

    private static String shopTitle(ObjectShop shop) {
        String name = shop.getShopDisplayName();
        if (!name.contains("%img_offset_")) return name;
        String id = shop.getShopName().replace('_', ' ');
        return id.isEmpty() ? "" : Character.toUpperCase(id.charAt(0)) + id.substring(1);
    }

    private static boolean canAccess(Player player, Session session, ObjectShop shop) {
        if (shop == null) return false;
        boolean initial = shop.getShopName().equals(session.initialShop);
        return (initial || player.hasPermission("ultimateshop.menu")) && allowed(player, shop, initial && session.bypass);
    }

    private static boolean allowed(Player player, ObjectShop shop, boolean bypass) {
        ObjectMenu menu = shop.getShopMenuObject();
        return !categoryGroup(shop).isEmpty() && menu != null && menu.getConfig() != null
                && menu.getConfig().getBoolean("dialog-engine.enabled", true)
                && (bypass || menu.getCondition().getAllBoolean(new ObjectThingRun(player)));
    }

    private Offers offers(ObjectItem item) {
        boolean buy = !item.getBuyPrice().empty;
        boolean directSell = !item.getSellPrice().empty;
        boolean modifier = !directSell && item.isPriceModifierEnabled() && !item.getRawSellPrice().empty
                && ConfigManager.configManager.getBoolean("sell.price-modifier.item-sell-menu.enabled")
                && !ConfigManager.configManager.getString("sell.price-modifier.item-sell-menu.menu", "").isEmpty();
        return new Offers(buy, directSell || modifier, directSell && item.isEnableSellAll());
    }

    private void putPrice(Map<String, String> values, String side, TradeQuote quote) {
        values.put("us_" + side + "_price", dialogs.escape(quote.price()));
        values.put("us_" + side + "_price_display", dialogs.escape(quote.display()));
        values.put("us_" + side + "_points", dialogs.escape(quote.points()));
        values.put("us_" + side + "_has_vault", Boolean.toString(quote.hasVault()));
        values.put("us_" + side + "_has_points", Boolean.toString(!quote.points().isEmpty()));
    }

    private TradeQuote price(Player player, ObjectItem item, boolean buy, int amount) {
        ObjectUseTimesCache cache = ShopHelper.getPlayerUseTimesCache(item, player);
        if (cache == null) return TradeQuote.UNAVAILABLE;
        cache.refreshTimes();
        ObjectPrices prices = buy ? item.getBuyPrice() : item.getDisplaySellPrice();
        var parts = buy ? prices.take(ItemStorage.of(player.getInventory()), player, cache.getBuyUseTimes(), amount, true).getResultMap()
                : prices.give(player, cache.getSellUseTimes(), amount).getResultMapForSellMultiplierDisplay(player);
        if (parts.isEmpty()) return TradeQuote.UNAVAILABLE;

        var numeric = new StringJoiner(" / ");
        var display = new StringJoiner(" / ");
        BigDecimal points = null;
        boolean vault = false;
        for (var entry : parts.entrySet()) {
            String economy = economyPlugin(entry.getKey());
            vault |= "Vault".equals(economy);
            boolean playerPoints = "PlayerPoints".equals(economy);
            BigDecimal value = entry.getValue();
            if (playerPoints) {
                // PlayerPoints takes and gives whole points through UltimateShop's economy hook.
                value = value.setScale(0, RoundingMode.DOWN);
                points = points == null ? value : points.add(value);
            }
            String status = entry.getKey() instanceof ObjectSinglePrice price
                    ? cleanStatus(price.getDisplayStatus(player, amount, entry.getValue())) : "";
            String number = MathUtil.toDisplayString(value);
            String statusSuffix = status.isEmpty() ? "" : " " + status;
            numeric.add(number + statusSuffix);
            display.add(number + (playerPoints ? " Points" : "") + statusSuffix);
        }
        return new TradeQuote(numeric.toString(), display.toString(),
                points == null ? "" : MathUtil.toDisplayString(points), vault);
    }

    private static String economyPlugin(AbstractSingleThing price) {
        ConfigurationSection config = price.getSingleSection();
        return price.type == ThingType.HOOK_ECONOMY && config != null ? config.getString("economy-plugin", "") : "";
    }

    private static String cleanStatus(String status) {
        if (status == null) return "";
        String cleaned = org.bukkit.ChatColor.stripColor(status.replace('&', '§'))
                .replaceAll("[\\p{Co}\\p{So}\\uFE0F\\u200D]", "").trim();
        return "-".equals(cleaned) ? "" : cleaned;
    }

    private static String productName(Player player, ObjectItem item, ItemStack stack) {
        String localized = plainProductName(TextUtil.localizeVanillaNames(item.getDisplayName(player, false), player));
        if (localized.isBlank() && stack != null) return readableKey(stack.getType().getKey().getKey());
        return localized;
    }

    private static String plainProductName(String name) {
        if (name == null) return "";
        String unstyled = NAME_STYLE_TAG.matcher(name).replaceAll("");
        return UNRESOLVED_NAME.matcher(unstyled).replaceAll(match -> Matcher.quoteReplacement(readableKey(match.group(1))));
    }

    private static String readableKey(String key) {
        return java.util.Arrays.stream(key.split("_")).filter(word -> !word.isEmpty())
                .map(word -> Character.toUpperCase(word.charAt(0)) + word.substring(1))
                .collect(Collectors.joining(" "));
    }

    private String label(String value, int width) {
        String plain = org.bukkit.ChatColor.stripColor(value.replace('&', '§')).replace('§', '&')
                .replace('\n', ' ').replace('\r', ' ').trim();
        int length = plain.codePointCount(0, plain.length());
        return dialogs.escape(length <= width ? plain : plain.substring(0, plain.offsetByCodePoints(0, width - 1)) + "…");
    }

    private void registerSlot(String name, int index) {
        dialogs.registerContainer(plugin, name, new DialogContainer() {
            @Override
            public Inventory inventory(Player player) {
                Session session = sessions.get(player.getUniqueId());
                return session == null || session.view == null ? null : session.view.slots()[index];
            }

            @Override
            public boolean mayTake(Player viewer, int slot, ItemStack stack) {
                return false;
            }

            @Override
            public boolean mayPlace(Player viewer, int slot, ItemStack stack) {
                return false;
            }
        });
    }

    @EventHandler
    public void onClose(DialogCloseEvent event) {
        if (!DIALOG_ID.equals(event.getDialogId())) return;
        Player player = event.getPlayer();
        Session session = session(player, event.getValues().get("us_session"));
        if (session != null && sessions.remove(player.getUniqueId(), session)) closeMenu(player, session);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        sessions.remove(event.getPlayer().getUniqueId());
    }

    private Session session(Player player, String token) {
        Session session = sessions.get(player.getUniqueId());
        return session != null && session.token.equals(token) ? session : null;
    }

    private void closeMenu(Player player, Session session) {
        View view = session.view;
        if (view != null) view.shop().getShopMenuObject().doCloseAction(player);
    }

    private static int maxAmount(ObjectItem item) {
        if (!item.getBuyMore() || item.getBuyMoreMenu() == null) return 1;
        return Math.min(9999, Math.max(1, item.getBuyMoreMenu().getSection().getInt("max-amount", 64)));
    }

    private static int pageCount(int size, int limit) {
        return Math.max(1, (size + limit - 1) / limit);
    }

    private static <T> List<T> slice(List<T> items, int page, int limit) {
        int start = (page - 1) * limit;
        return items.subList(start, Math.min(start + limit, items.size()));
    }

    private static int bounded(int value, int max) {
        return Math.min(Math.max(value, 1), max);
    }

    private static int number(String text, int fallback) {
        if (text == null) return fallback;
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static Inventory display(ItemStack item) {
        if (item == null || item.getType().isAir()) return null;
        Inventory inventory = Bukkit.createInventory(null, 9);
        ItemStack preview = item.clone();
        // A stack with count 0 serializes as air. Unstackables also need a valid hover count.
        preview.setAmount(Math.max(1, Math.min(item.getAmount(), item.getMaxStackSize())));
        inventory.setItem(0, preview);
        return inventory;
    }

    private static final class Session {
        private final String token = UUID.randomUUID().toString();
        private final String initialShop;
        private final boolean bypass;
        private View view;

        private Session(String initialShop, boolean bypass) {
            this.initialShop = initialShop;
            this.bypass = bypass;
        }
    }

    private record Product(ObjectShop shop, ObjectItem item, AbstractButton button) {
    }

    private record Offers(boolean buy, boolean sell, boolean sellAll) {
        private static final Offers NONE = new Offers(false, false, false);
    }

    private record TradeQuote(String price, String display, String points, boolean hasVault) {
        private static final TradeQuote NO_OFFER = new TradeQuote("No offer", "No offer", "", false);
        private static final TradeQuote UNAVAILABLE = new TradeQuote("Unavailable", "Unavailable", "", false);
    }

    private record Catalog(List<Product> products, ObjectShop first, int firstIndexOfOpenedShop) {
    }

    private record View(ObjectShop shop, List<Product> products, Map<Integer, ObjectShop> categories, Product selected,
                        Inventory[] slots, int pageCount, ObjectShop otherGroup, boolean quantity) {
    }
}
