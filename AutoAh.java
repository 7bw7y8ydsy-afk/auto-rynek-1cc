package pl.autoah;

import com.mojang.brigadier.arguments.LongArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.PotionContentsComponent;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.inventory.Inventory;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.item.ArrowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.PotionItem;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;

import java.util.*;
import java.util.regex.*;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class AutoAh implements ClientModInitializer {
    // ===== DOPASUJ DO SWOJEGO SERWERA =====
    static final String SEARCH_CMD = "ah";          // otwiera rynek (bez /)
    static final String SELL_CMD = "ah sell %d";    // wystawia item z ręki
    // np. "» Cena: 450$" (linie "Ostatnio sprzedane" i "Średnio" są pomijane)
    static final Pattern PRICE = Pattern.compile("Cena:\\s*(\\d[\\d., \u00a0]*)\\s*([kKmM])?\\s*\\$");
    static final Pattern CONFIRM = Pattern.compile("(?iu)confirm|potwierd|akceptuj|^\\W*tak\\b");
    static final int PREV_SLOT = 48, NEXT_SLOT = 50; // strzałki obok bariery
    static final int SORT_SLOT = 53;                // repeater
    static final int OFFER_SLOTS = 45;               // 5 górnych rzędów to oferty
    static final int DELAY = 20;                    // ticki (20 = 1 s)
    static final int MAX_PAGES = 50;
    static final long DEFAULT_PRICE = 500;          // za sztukę, gdy nie ma ofert
    static final long HIGH_MARKET_PRICE = 500;      // za sztukę, gdy oferty są za drogie
    static final long TOO_EXPENSIVE = 1500;         // powyżej tej ceny za sztukę bierzemy HIGH_MARKET_PRICE
    static final long BIG_UNDERCUT_FROM = 1099;     // od tej ceny do TOO_EXPENSIVE: o 100$ taniej
    long minPrice = 100;                            // nigdy nie wystawiaj taniej

    enum State { IDLE, CHEST_OPEN, CHEST_TAKE, HOLD, REOPEN, SORT, SCAN, SELL, VERIFY }
    State state = State.IDLE;
    int wait, pages, invSlot, retries, sortClicks, confirmClicks, chestTries;
    BlockHitResult chest; // zapamiętana skrzynia z potkami
    int listed, sold;
    long earned;
    // wiadomości serwera; ^ chroni przed fałszywkami pisanymi przez graczy
    static final Pattern SOLD = Pattern.compile("^\\W*Rynek\\W+Sprzedałeś .{0,30}?[Mm]ikstur");
    static final Pattern PAYOUT = Pattern.compile(
            "^\\W*Rynek\\W+(?:Rynek:\\s*)?\\+\\s*(\\d[\\d., \u00a0]*[kKmM]?)\\s*\\$\\s*za sprzedane");
    long sellPrice;
    String sellKey = "";
    String lastPage = "";
    final Map<String, Long> cheapest = new HashMap<>(); // cena za 1 sztukę

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((d, r) -> d.register(literal("autoah")
            .then(literal("skrzynia").executes(c -> { setChest(); return 1; }))
            .then(literal("start").executes(c -> { start(); return 1; }))
            .then(literal("stop").executes(c -> { stop("Zatrzymano."); return 1; }))
            .then(literal("min").then(argument("cena", LongArgumentType.longArg(1)).executes(c -> {
                minPrice = LongArgumentType.getLong(c, "cena");
                msg("Cena minimalna: " + minPrice);
                return 1;
            })))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            String text = message.getString().replaceAll("§.", "");
            if (SOLD.matcher(text).find()) sold++;
            Matcher m = PAYOUT.matcher(text);
            if (m.find()) earned += Math.max(0, parsePrice("Cena: " + m.group(1) + "$"));
        });

        HudRenderCallback.EVENT.register((ctx, tickCounter) -> {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc.options.hudHidden) return;
            int x = 6, y = 6, w = 150, h = 58;
            ctx.fill(x, y, x + w, y + h, 0xC0101018);       // tło
            ctx.fill(x, y, x + w, y + 2, 0xFFFFAA00);       // złoty pasek
            ctx.fill(x + 6, y + 18, x + w - 6, y + 19, 0x40FFFFFF);
            String status = switch (state) {
                case IDLE -> "Wyłączony";
                case REOPEN -> "Czeka";
                case SORT, SCAN -> "Skanuje";
                case CHEST_OPEN, CHEST_TAKE -> "Skrzynia";
                default -> "Wystawia";
            };
            int color = state == State.IDLE ? 0xFFFF5555 : state == State.REOPEN ? 0xFFFFFF55 : 0xFF55FF55;
            ctx.drawTextWithShadow(mc.textRenderer, "AutoAH", x + 6, y + 7, 0xFFFFAA00);
            ctx.drawTextWithShadow(mc.textRenderer, status,
                    x + w - 6 - mc.textRenderer.getWidth(status), y + 7, color);
            row(ctx, mc, y + 23, "Wystawione", String.valueOf(listed), 0xFFFFFFFF);
            row(ctx, mc, y + 34, "Sprzedane", String.valueOf(sold), 0xFF55FFFF);
            String money = String.format(Locale.US, "%,d", earned).replace(',', ' ') + "$";
            row(ctx, mc, y + 45, "Zarobione", money, 0xFF55FF55);
        });
    }

    static void row(DrawContext ctx, MinecraftClient mc, int y, String label, String value, int color) {
        ctx.drawTextWithShadow(mc.textRenderer, label, 12, y, 0xFFAAAAAA);
        ctx.drawTextWithShadow(mc.textRenderer, value, 150 - mc.textRenderer.getWidth(value), y, color);
    }

    void start() {
        if (neededKeys(MinecraftClient.getInstance()).isEmpty()) {
            goToChest("Nie masz potki Siły II ani Szybkości II w ekwipunku.");
            return;
        }
        sortClicks = 0;
        cheapest.clear();
        pages = 0;
        retries = 0;
        lastPage = "";
        state = State.SORT;
        wait = 40;
        // wysyłamy w następnym ticku, po zamknięciu czatu
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.send(() -> mc.player.networkHandler.sendChatCommand(SEARCH_CMD));
    }

    // nowa runda: otwieramy rynek dopiero, gdy nie masz otwartego czatu ani okna
    void reopen(MinecraftClient mc) {
        if (mc.currentScreen != null) return;
        cheapest.clear();
        pages = 0;
        retries = 0;
        sortClicks = 0;
        lastPage = "";
        mc.player.networkHandler.sendChatCommand(SEARCH_CMD);
        state = State.SORT;
        wait = 40;
    }

    void tick(MinecraftClient mc) {
        if (state == State.IDLE) return;
        if (mc.player == null) { state = State.IDLE; return; }
        if (wait-- > 0) return;
        switch (state) {
            case CHEST_OPEN -> chestOpen(mc);
            case CHEST_TAKE -> chestTake(mc);
            case HOLD -> hold(mc);
            case REOPEN -> reopen(mc);
            case SORT -> sort(mc);
            case SCAN -> scan(mc);
            case SELL -> sell(mc);
            case VERIFY -> verify(mc);
            default -> {}
        }
    }

    void setChest() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                && mc.world.getBlockEntity(hit.getBlockPos()) instanceof Inventory) {
            chest = hit;
            msg("Zapamiętałem skrzynię: " + hit.getBlockPos().toShortString());
        } else {
            msg("Popatrz na skrzynię z potkami i wpisz komendę jeszcze raz.");
        }
    }

    void goToChest(String why) {
        if (chest == null) { stop(why + " Ustaw skrzynię: /autoah skrzynia"); return; }
        msg(why + " Biorę ze skrzyni.");
        chestTries = 0;
        state = State.CHEST_OPEN;
        wait = 20;
    }

    void chestOpen(MinecraftClient mc) {
        if (mc.currentScreen != null) return;
        if (!(mc.world.getBlockEntity(chest.getBlockPos()) instanceof Inventory)
                || mc.player.getEyePos().distanceTo(chest.getBlockPos().toCenterPos()) > 4.5) {
            stop("Stoisz za daleko od skrzyni albo jej nie ma.");
            return;
        }
        mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, chest);
        state = State.CHEST_TAKE;
        wait = 20;
    }

    void chestTake(MinecraftClient mc) {
        if (!(mc.currentScreen instanceof HandledScreen<?> screen)) {
            if (++chestTries > 3) { stop("Nie mogę otworzyć skrzyni."); return; }
            state = State.CHEST_OPEN;
            wait = 20;
            return;
        }
        ScreenHandler h = screen.getScreenHandler();
        // to nie może być rynek, bo kliknięcie kupiłoby ofertę
        if (h.slots.size() >= 54 && h.getSlot(49).getStack().isOf(Items.BARRIER)) {
            mc.player.closeHandledScreen();
            stop("To nie jest skrzynia.");
            return;
        }
        if (mc.player.getInventory().getEmptySlot() != -1) {
            for (Slot slot : h.slots) {
                if (slot.inventory == mc.player.getInventory() || !isWanted(slot.getStack())) continue;
                mc.interactionManager.clickSlot(h.syncId, slot.id, 0, SlotActionType.QUICK_MOVE, mc.player);
                wait = 5; // po jednej potce
                return;
            }
        }
        mc.player.closeHandledScreen();
        if (neededKeys(mc).isEmpty()) { stop("W skrzyni nie ma już potek Siły II ani Szybkości II."); return; }
        state = State.REOPEN;
        wait = 20;
    }

    static Set<String> neededKeys(MinecraftClient mc) {
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 36; i++) {
            ItemStack st = mc.player.getInventory().getStack(i);
            if (isWanted(st)) keys.add(key(st));
        }
        return keys;
    }

    // klika repeater, aż ceny na stronie będą rosnąć (od najtańszej)
    void sort(MinecraftClient mc) {
        if (!(mc.currentScreen instanceof HandledScreen<?> screen)) {
            stop("Okno rynku nie jest otwarte.");
            return;
        }
        ScreenHandler h = screen.getScreenHandler();
        if (h.slots.size() < 54 || !h.getSlot(SORT_SLOT).getStack().isOf(Items.REPEATER)) {
            stop("Nie widzę repeatera do sortowania.");
            return;
        }
        List<Long> prices = new ArrayList<>();
        for (int i = 0; i < OFFER_SLOTS; i++) {
            long price = parsePrice(lore(h.getSlot(i).getStack()));
            if (price > 0) prices.add(price);
        }
        boolean ascending = prices.size() < 2 || prices.get(0) <= prices.get(prices.size() - 1);
        for (int i = 1; i < prices.size(); i++)
            if (prices.get(i) < prices.get(i - 1)) ascending = false;
        if (ascending && !prices.isEmpty()) {
            state = State.SCAN;
            return;
        }
        if (++sortClicks > 8) {
            stop("Nie udało się ustawić sortowania od najtańszej.");
            return;
        }
        mc.interactionManager.clickSlot(h.syncId, SORT_SLOT, 0, SlotActionType.PICKUP, mc.player);
        wait = DELAY * 2;
    }

    void scan(MinecraftClient mc) {
        if (!(mc.currentScreen instanceof HandledScreen<?> screen)) {
            stop("Okno rynku nie jest otwarte.");
            return;
        }
        ScreenHandler h = screen.getScreenHandler();
        if (h.slots.size() < 54 || !screen.getTitle().getString().contains("Rynek")) {
            stop("To nie jest menu Rynek.");
            return;
        }
        StringBuilder signature = new StringBuilder();
        Map<String, Long> found = new HashMap<>();
        String me = mc.player.getName().getString();

        for (int i = 0; i < OFFER_SLOTS; i++) {
            ItemStack st = h.getSlot(i).getStack();
            if (st.isEmpty()) continue;
            String lore = lore(st);
            signature.append(i).append(st.getName().getString()).append(st.getCount())
                    .append(lore.replaceAll("(?i).*(czas|wygasa|pozosta|expire).*", ""));
            if (!isWanted(st) || Pattern.compile("Wystawił:\\s*" + Pattern.quote(me) + "(?!\\w)").matcher(lore).find()) continue;
            long price = parsePrice(lore);
            if (price > 0 && price / st.getCount() * st.getCount() - 1 >= minPrice) found.merge(key(st), price / st.getCount(), Math::min);
        }

        String page = signature.toString();
        if (pages > 0 && page.equals(lastPage) && ++retries < 4) { // serwer jeszcze nie zmienił strony
            wait = DELAY;
            return;
        }
        boolean repeated = pages > 0 && page.equals(lastPage);
        found.forEach((k, v) -> cheapest.merge(k, v, Math::min));
        lastPage = page;
        retries = 0;

        if (!repeated && !cheapest.keySet().containsAll(neededKeys(mc))
                && h.getSlot(NEXT_SLOT).getStack().getItem() instanceof ArrowItem
                && ++pages < MAX_PAGES) {
            mc.interactionManager.clickSlot(h.syncId, NEXT_SLOT, 0, SlotActionType.PICKUP, mc.player);
            wait = DELAY;
            return;
        }
        mc.player.closeHandledScreen();
        cheapest.forEach((k, v) -> msg("Najtańsza: " + v + "$ (" + k + ")"));
        invSlot = 0;
        state = State.SELL;
        wait = DELAY;
    }

    void sell(MinecraftClient mc) {
        var inv = mc.player.getInventory();
        for (; invSlot < 36; invSlot++) {
            ItemStack st = inv.getStack(invSlot);
            if (!isWanted(st)) continue;
            Long low = cheapest.get(key(st));
            // brak ofert albo za drogie = stała cena
            long price = low == null ? DEFAULT_PRICE * st.getCount()
                    : low > TOO_EXPENSIVE ? HIGH_MARKET_PRICE * st.getCount()
                    : low >= BIG_UNDERCUT_FROM ? (low - 100) * st.getCount()
                    : low * st.getCount() - 1;
            if (price < minPrice) { msg("Pomijam (poniżej minimum): " + st.getName().getString()); continue; }

            int hotbar = invSlot;
            if (invSlot > 8) {
                hotbar = 8;
                mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId,
                        invSlot, hotbar, SlotActionType.SWAP, mc.player);
                invSlot = hotbar;
            }
            inv.selectedSlot = hotbar;
            mc.player.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(hotbar));
            sellPrice = price;
            sellKey = key(st);
            state = State.HOLD;
            wait = 15;
            return;
        }
        retryLater("Brak ceny dla Twoich potek.");
    }

    // komende wysylamy dopiero, gdy potka na pewno jest w rece
    void hold(MinecraftClient mc) {
        if (mc.currentScreen != null) return;
        ItemStack hand = mc.player.getMainHandStack();
        if (!isWanted(hand) || !key(hand).equals(sellKey)) {
            invSlot = 0;
            state = State.SELL;
            wait = DELAY;
            return;
        }
        mc.player.networkHandler.sendChatCommand(String.format(SELL_CMD, sellPrice));
        confirmClicks = 0;
        state = State.VERIFY;
        wait = 30;
    }

    // np. limit ofert albo lag: nie konczymy, tylko probujemy pozniej
    void retryLater(String why) {
        msg(why + " Próbuję ponownie za 15 s.");
        state = State.REOPEN;
        wait = 300;
    }

    void verify(MinecraftClient mc) {
        if (mc.currentScreen instanceof HandledScreen<?> screen) {
            ScreenHandler h = screen.getScreenHandler();
            // w rynku (bariera na dole) NIGDY nie klikamy ofert, żeby niczego nie kupić
            boolean market = h.slots.size() >= 54 && h.getSlot(49).getStack().isOf(Items.BARRIER);
            if (!market) {
                for (Slot s : h.slots) {
                    if (s.inventory == mc.player.getInventory() || !s.hasStack()) continue;
                    ItemStack st = s.getStack();
                    boolean green = st.isOf(Items.LIME_STAINED_GLASS_PANE) || st.isOf(Items.GREEN_STAINED_GLASS_PANE)
                            || st.isOf(Items.LIME_CONCRETE) || st.isOf(Items.GREEN_CONCRETE)
                            || st.isOf(Items.LIME_WOOL) || st.isOf(Items.GREEN_WOOL)
                            || st.isOf(Items.LIME_DYE);
                    if (confirmClicks < 3 && (green || CONFIRM.matcher(st.getName().getString()).find())) {
                        confirmClicks++;
                        mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.PICKUP, mc.player);
                        wait = DELAY;
                        return;
                    }
                }
            }
            mc.player.closeHandledScreen();
        }
        if (mc.player.getInventory().getStack(invSlot).getItem() instanceof PotionItem) {
            retryLater("Nie udało się wystawić (limit ofert?).");
            return;
        }
        listed++;
        if (neededKeys(mc).isEmpty()) {
            goToChest("Nie masz już potek Siły II ani Szybkości II.");
            return;
        }
        state = State.REOPEN;
        wait = 100; // 5 s przerwy, można wpisać /autoah stop
    }

    static boolean isWanted(ItemStack st) {
        if (!(st.getItem() instanceof PotionItem)) return false;
        PotionContentsComponent c = st.get(DataComponentTypes.POTION_CONTENTS);
        if (c == null) return false;
        for (StatusEffectInstance e : c.getEffects())
            if ((e.getEffectType().equals(StatusEffects.STRENGTH) || e.getEffectType().equals(StatusEffects.SPEED))
                    && e.getAmplifier() == 1) return true;
        return false;
    }

    // trwałe i różne czasy działania mają osobne ceny
    static String key(ItemStack st) {
        List<String> effects = new ArrayList<>();
        for (StatusEffectInstance e : st.get(DataComponentTypes.POTION_CONTENTS).getEffects())
            effects.add(e.getEffectType().getIdAsString() + " " + (e.getAmplifier() + 1)
                    + " " + e.getDuration() / 20 + "s");
        Collections.sort(effects);
        // zwykłe i rzucane mają wspólną cenę (liczy się najtańsza oferta)
        return Registries.ITEM.getId(st.getItem()).getPath().replace("splash_potion", "potion") + " " + effects;
    }

    static String lore(ItemStack st) {
        LoreComponent l = st.get(DataComponentTypes.LORE);
        if (l == null) return "";
        StringBuilder b = new StringBuilder();
        for (Text t : l.lines()) b.append(t.getString()).append('\n');
        return b.toString();
    }

    static long parsePrice(String lore) {
        Matcher m = PRICE.matcher(lore);
        if (!m.find()) return -1;
        String n = m.group(1).replaceAll("[ \u00a0]", ""), suffix = m.group(2);
        if (suffix == null && n.matches("\\d{1,3}([.,]\\d{3})+")) n = n.replaceAll("[.,]", "");
        double mult = suffix == null ? 1 : suffix.equalsIgnoreCase("k") ? 1e3 : 1e6;
        try { return Math.round(Double.parseDouble(n.replace(',', '.')) * mult); }
        catch (NumberFormatException e) { return -1; }
    }

    void stop(String why) { state = State.IDLE; msg(why); }

    static void msg(String s) {
        var p = MinecraftClient.getInstance().player;
        if (p != null) p.sendMessage(Text.literal("[AutoAH] " + s), false);
    }
}
