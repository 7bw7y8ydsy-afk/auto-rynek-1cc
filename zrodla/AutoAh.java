package pl.autoah;

import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.*;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

public class AutoAh implements ClientModInitializer {
    static final Pattern PRICE = Pattern.compile("Cena:\\s*(\\d[\\d., \u00a0]*)\\s*([kKmM])?\\s*\\$");
    static final Pattern CONFIRM = Pattern.compile("(?iu)confirm|potwierd|akceptuj|^\\W*tak\\b");
    static final Pattern SOLD = Pattern.compile("^\\W*Rynek\\W+Sprzedałeś .{0,30}?[Mm]ikstur");
    static final Pattern PAYOUT = Pattern.compile("^\\W*Rynek\\W+(?:Rynek:\\s*)?\\+\\s*(\\d[\\d., \u00a0]*[kKmM]?)\\s*\\$\\s*za sprzedane");

    enum State { IDLE, CHEST_OPEN, CHEST_TAKE, HOLD, REOPEN, SORT, SCAN, SELL, VERIFY }

    /** Progi cenowe, osobno dla Siły II i Szybkości II. */
    static final class Prices {
        long min = 100;          // poniżej tej ceny nie wystawia
        long fallback = 500;     // cena, gdy brak ofert albo rynek powyżej progu
        long max = 1500;         // próg "za drogo"
        long bigFrom = 1099;     // od tej ceny rynkowej podcina o "cut"
        long cut = 100;
    }
    static final int STRENGTH = 0, SPEED = 1;
    static final String[] IDS = {"sila", "speed"};
    static final String[] NAMES = {"Siła II", "Szybkość II"};
    static final String[] SETTINGS = {"min", "domyslna", "prog", "odpodciecia", "podciecie"};

    final Prices[] prices = {new Prices(), new Prices()};
    long outlierPercent = 30;

    State state = State.IDLE;
    int wait, pages, invSlot, retries, sortClicks, confirmClicks, chestTries;
    class_3965 chest;
    int listed, sold;
    long earned, runTicks, sellPrice;
    final long[] lastPrice = {-1, -1};
    String sellKey = "", lastPage = "";
    final Map<String, List<Long>> offers = new HashMap<>();
    class_304 toggleKey, guiKey;
    boolean keyWasDown, guiKeyWasDown, openGui;
    final List<String> ignored = new ArrayList<>();

    public void onInitializeClient() {
        load();
        toggleKey = KeyBindingHelper.registerKeyBinding(
                new class_304("AutoAH: start/stop", class_3675.class_307.field_1668, 75 /* K */, "AutoAH"));
        guiKey = KeyBindingHelper.registerKeyBinding(
                new class_304("AutoAH: pomijani gracze", class_3675.class_307.field_1668, 74 /* J */, "AutoAH"));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            LiteralArgumentBuilder<FabricClientCommandSource> root = ClientCommandManager.literal("autoah");
            root.then(ClientCommandManager.literal("skrzynia").executes(c -> { setChest(); return 1; }));
            root.then(ClientCommandManager.literal("start").executes(c -> { start(); return 1; }));
            root.then(ClientCommandManager.literal("stop").executes(c -> { stopManual(); return 1; }));
            root.then(ClientCommandManager.literal("ustawienia").executes(c -> { showSettings(); return 1; }));
            root.then(ClientCommandManager.literal("zanizone").then(
                    ClientCommandManager.argument("procent", LongArgumentType.longArg(0, 99)).executes(c -> {
                        outlierPercent = LongArgumentType.getLong(c, "procent");
                        save();
                        msg(outlierPercent == 0 ? "Ochrona przed zaniżonymi wyłączona."
                                : "Pomijam najtańszą, gdy jest o " + outlierPercent + "% tańsza od następnej.");
                        return 1;
                    })));
            root.then(ClientCommandManager.literal("gui").executes(c -> { openGui = true; return 1; }));
            for (int s = 0; s < SETTINGS.length; s++) root.then(setting(s, -1));
            for (int t = 0; t < 2; t++) {
                LiteralArgumentBuilder<FabricClientCommandSource> type = ClientCommandManager.literal(IDS[t]);
                for (int s = 0; s < SETTINGS.length; s++) type.then(setting(s, t));
                root.then(type);
            }
            dispatcher.register(root);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register(this::onMessage);
        HudRenderCallback.EVENT.register((ctx, delta) -> hud(ctx));
    }

    // ---------- ustawienia ----------

    LiteralArgumentBuilder<FabricClientCommandSource> setting(int setting, int type) {
        LiteralArgumentBuilder<FabricClientCommandSource> node = ClientCommandManager.literal(SETTINGS[setting]);
        node.then(ClientCommandManager.argument("kwota", LongArgumentType.longArg(1)).executes(c -> {
            long v = LongArgumentType.getLong(c, "kwota");
            for (int t = 0; t < 2; t++) {
                if (type >= 0 && t != type) continue;
                Prices p = prices[t];
                switch (setting) {
                    case 0 -> p.min = v;
                    case 1 -> p.fallback = v;
                    case 2 -> p.max = v;
                    case 3 -> p.bigFrom = v;
                    default -> p.cut = v;
                }
            }
            save();
            msg(SETTINGS[setting] + " = " + v + "$ (" + (type < 0 ? "obie potki" : NAMES[type]) + ")");
            return 1;
        }));
        return node;
    }

    void showSettings() {
        for (int t = 0; t < 2; t++) {
            Prices p = prices[t];
            msg(NAMES[t] + ": min " + p.min + ", domyslna " + p.fallback + ", prog " + p.max
                    + ", odpodciecia " + p.bigFrom + ", podciecie " + p.cut);
        }
        msg("zanizone: " + outlierPercent + "%");
    }

    static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("autoah.properties");
    }

    void save() {
        Properties cfg = new Properties();
        for (int t = 0; t < 2; t++) {
            Prices p = prices[t];
            long[] v = {p.min, p.fallback, p.max, p.bigFrom, p.cut};
            for (int s = 0; s < v.length; s++) cfg.setProperty(IDS[t] + "." + SETTINGS[s], Long.toString(v[s]));
        }
        cfg.setProperty("pomijani", String.join(",", ignored));
        cfg.setProperty("zanizone", Long.toString(outlierPercent));
        if (chest != null) {
            class_2338 b = chest.method_17777();
            cfg.setProperty("skrzynia", b.method_10263() + "," + b.method_10264() + "," + b.method_10260()
                    + "," + chest.method_17780().ordinal());
        }
        try (Writer out = Files.newBufferedWriter(configFile())) {
            cfg.store(out, "AutoAH");
        } catch (IOException e) {
            msg("Nie udało się zapisać ustawień.");
        }
    }

    void load() {
        if (!Files.exists(configFile())) return;
        Properties cfg = new Properties();
        try (Reader in = Files.newBufferedReader(configFile())) {
            cfg.load(in);
        } catch (IOException | IllegalArgumentException e) {
            return;
        }
        for (int t = 0; t < 2; t++) {
            Prices p = prices[t];
            p.min = num(cfg, IDS[t] + ".min", p.min);
            p.fallback = num(cfg, IDS[t] + ".domyslna", p.fallback);
            p.max = num(cfg, IDS[t] + ".prog", p.max);
            p.bigFrom = num(cfg, IDS[t] + ".odpodciecia", p.bigFrom);
            p.cut = num(cfg, IDS[t] + ".podciecie", p.cut);
        }
        for (String nick : cfg.getProperty("pomijani", "").split(",")) addIgnored(nick);
        outlierPercent = num(cfg, "zanizone", outlierPercent);
        String c = cfg.getProperty("skrzynia");
        if (c != null) {
            try {
                String[] a = c.split(",");
                class_2338 b = new class_2338(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]));
                chest = new class_3965(b.method_46558(), class_2350.values()[Integer.parseInt(a[3])], b, false);
            } catch (RuntimeException e) {
                chest = null;
            }
        }
    }

    static long num(Properties cfg, String key, long def) {
        try {
            return Long.parseLong(cfg.getProperty(key, "").trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ---------- sterowanie ----------

    void pollKey(class_310 mc) {
        if (mc.field_1724 == null) return;
        int code = KeyBindingHelper.getBoundKeyOf(toggleKey).method_1444();
        if (code < 32) return;
        boolean down = class_3675.method_15987(mc.method_22683().method_4490(), code);
        // działa też przy otwartym rynku/skrzyni, ale nie na czacie czy w menu
        if (down && !keyWasDown && (mc.field_1755 == null || mc.field_1755 instanceof class_465)) {
            if (state == State.IDLE) start(); else stopManual();
        }
        keyWasDown = down;
    }

    void pollGui(class_310 mc) {
        if (mc.field_1724 == null) return;
        int code = KeyBindingHelper.getBoundKeyOf(guiKey).method_1444();
        boolean down = code >= 32 && class_3675.method_15987(mc.method_22683().method_4490(), code);
        boolean pressed = down && !guiKeyWasDown && mc.field_1755 == null;
        guiKeyWasDown = down;
        if (pressed || openGui) {
            openGui = false;
            if (state != State.IDLE) stopManual();
            mc.method_1507(new IgnoreScreen(this));
        }
    }

    boolean addIgnored(String nick) {
        String n = nick.trim();
        if (n.isEmpty() || n.contains(",") || ignored.stream().anyMatch(n::equalsIgnoreCase)) return false;
        ignored.add(n);
        return true;
    }

    /** Czy ofertę wystawił gracz z listy pomijanych. */
    boolean isIgnored(String lore) {
        for (String nick : ignored) {
            if (Pattern.compile("(?iu)Wystawił:\\s*" + Pattern.quote(nick) + "(?!\\w)").matcher(lore).find()) return true;
        }
        return false;
    }

    void start() {
        class_310 mc = class_310.method_1551();
        if (neededKeys(mc).isEmpty()) {
            goToChest("Nie masz potki Siły II ani Szybkości II w ekwipunku.");
            return;
        }
        sortClicks = 0;
        offers.clear();
        pages = 0;
        retries = 0;
        lastPage = "";
        state = State.SORT;
        wait = 40;
        mc.method_63588(() -> mc.field_1724.field_3944.method_45730("ah"));
    }

    void reopen(class_310 mc) {
        if (mc.field_1755 != null) return;
        offers.clear();
        pages = 0;
        retries = 0;
        sortClicks = 0;
        lastPage = "";
        mc.field_1724.field_3944.method_45730("ah");
        state = State.SORT;
        wait = 40;
    }

    void tick(class_310 mc) {
        pollKey(mc);
        pollGui(mc);
        if (state == State.IDLE) return;
        if (mc.field_1724 == null) { state = State.IDLE; return; }
        runTicks++;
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
            default -> { }
        }
    }

    void setChest() {
        class_310 mc = class_310.method_1551();
        class_239 hit = mc.field_1765;
        if (hit instanceof class_3965 block && block.method_17783() == class_239.class_240.field_1332
                && mc.field_1687.method_8321(block.method_17777()) instanceof class_1263) {
            chest = block;
            save();
            msg("Zapamiętałem skrzynię: " + block.method_17777().method_23854());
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

    void chestOpen(class_310 mc) {
        if (mc.field_1755 != null) return;
        if (!(mc.field_1687.method_8321(chest.method_17777()) instanceof class_1263)
                || mc.field_1724.method_33571().method_1022(chest.method_17777().method_46558()) > 4.5) {
            stop("Stoisz za daleko od skrzyni albo jej nie ma.");
            return;
        }
        mc.field_1761.method_2896(mc.field_1724, class_1268.field_5808, chest);
        state = State.CHEST_TAKE;
        wait = 20;
    }

    void chestTake(class_310 mc) {
        if (!(mc.field_1755 instanceof class_465 screen)) {
            if (++chestTries > 3) { stop("Nie mogę otworzyć skrzyni."); return; }
            state = State.CHEST_OPEN;
            wait = 20;
            return;
        }
        class_1703 h = screen.method_17577();
        if (h.field_7761.size() >= 54 && h.method_7611(49).method_7677().method_31574(class_1802.field_8077)) {
            mc.field_1724.method_7346();
            stop("To nie jest skrzynia.");
            return;
        }
        if (mc.field_1724.method_31548().method_7376() != -1) {
            for (class_1735 slot : h.field_7761) {
                if (slot.field_7871 != mc.field_1724.method_31548() && isWanted(slot.method_7677())) {
                    mc.field_1761.method_2906(h.field_7763, slot.field_7874, 0, class_1713.field_7794, mc.field_1724);
                    wait = 5;
                    return;
                }
            }
        }
        mc.field_1724.method_7346();
        if (neededKeys(mc).isEmpty()) { stop("W skrzyni nie ma już potek Siły II ani Szybkości II."); return; }
        state = State.REOPEN;
        wait = 20;
    }

    // ---------- rynek ----------

    void sort(class_310 mc) {
        if (!(mc.field_1755 instanceof class_465 screen)) { stop("Okno rynku nie jest otwarte."); return; }
        class_1703 h = screen.method_17577();
        if (h.field_7761.size() < 54 || !h.method_7611(53).method_7677().method_31574(class_1802.field_8619)) {
            stop("Nie widzę repeatera do sortowania.");
            return;
        }
        List<Long> seen = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            long p = parsePrice(lore(h.method_7611(i).method_7677()));
            if (p > 0) seen.add(p);
        }
        boolean ascending = seen.size() < 2 || seen.get(0) <= seen.get(seen.size() - 1);
        for (int i = 1; i < seen.size(); i++) if (seen.get(i) < seen.get(i - 1)) ascending = false;
        if (ascending && !seen.isEmpty()) { state = State.SCAN; return; }
        if (++sortClicks > 8) { stop("Nie udało się ustawić sortowania od najtańszej."); return; }
        mc.field_1761.method_2906(h.field_7763, 53, 0, class_1713.field_7790, mc.field_1724);
        wait = 40;
    }

    void scan(class_310 mc) {
        if (!(mc.field_1755 instanceof class_465 screen)) { stop("Okno rynku nie jest otwarte."); return; }
        class_1703 h = screen.method_17577();
        if (h.field_7761.size() < 54 || !screen.method_25440().getString().contains("Rynek")) {
            stop("To nie jest menu Rynek.");
            return;
        }
        StringBuilder signature = new StringBuilder();
        Map<String, List<Long>> page = new HashMap<>();
        String me = mc.field_1724.method_5477().getString();
        for (int i = 0; i < 45; i++) {
            class_1799 st = h.method_7611(i).method_7677();
            if (st.method_7960()) continue;
            String l = lore(st);
            signature.append(i).append(st.method_7964().getString()).append(st.method_7947())
                    .append(l.replaceAll("(?i).*(czas|wygasa|pozosta|expire).*", ""));
            if (!isWanted(st)) continue;
            if (Pattern.compile("Wystawił:\\s*" + Pattern.quote(me) + "(?!\\w)").matcher(l).find()) continue;
            if (isIgnored(l)) continue;
            long total = parsePrice(l);
            if (total <= 0) continue;
            int count = st.method_7947();
            if (total / count * count - 1 < prices[type(st)].min) continue;
            page.computeIfAbsent(key(st), k -> new ArrayList<>()).add(total / count);
        }
        String sig = signature.toString();
        if (pages > 0 && sig.equals(lastPage) && ++retries < 4) { wait = 20; return; }
        boolean repeated = pages > 0 && sig.equals(lastPage);
        if (!repeated) page.forEach((k, v) -> offers.computeIfAbsent(k, x -> new ArrayList<>()).addAll(v));
        lastPage = sig;
        retries = 0;

        // do porównania zaniżonych potrzebne są co najmniej dwie oferty każdej potki
        int need = outlierPercent > 0 ? 2 : 1;
        boolean enough = true;
        for (String k : neededKeys(mc)) if (offers.getOrDefault(k, List.of()).size() < need) enough = false;
        if (!repeated && !enough && h.method_7611(50).method_7677().method_7909() instanceof class_1744 && ++pages < 50) {
            mc.field_1761.method_2906(h.field_7763, 50, 0, class_1713.field_7790, mc.field_1724);
            wait = 20;
            return;
        }
        mc.field_1724.method_7346();
        offers.forEach((k, v) -> msg("Najtańsza: " + market(v) + "$ (" + k + ")"));
        invSlot = 0;
        state = State.SELL;
        wait = 20;
    }

    /** Najtańsza cena, z pominięciem jednej podejrzanie niskiej oferty. */
    long market(List<Long> list) {
        Collections.sort(list);
        if (outlierPercent > 0 && list.size() >= 2
                && list.get(0) * 100 < list.get(1) * (100 - outlierPercent)) {
            return list.get(1);
        }
        return list.get(0);
    }

    long priceFor(Prices p, Long market, int count) {
        if (market == null || market > p.max) return p.fallback * count;
        if (market >= p.bigFrom) return (market - p.cut) * count;
        return market * count - 1;
    }

    void sell(class_310 mc) {
        class_1661 inv = mc.field_1724.method_31548();
        for (; invSlot < 36; invSlot++) {
            class_1799 st = inv.method_5438(invSlot);
            if (!isWanted(st)) continue;
            List<Long> list = offers.get(key(st));
            Prices p = prices[type(st)];
            long price = priceFor(p, list == null ? null : market(list), st.method_7947());
            if (price < p.min) { msg("Pomijam (poniżej minimum): " + st.method_7964().getString()); continue; }
            int hotbar = invSlot;
            if (invSlot > 8) {
                hotbar = 8;
                mc.field_1761.method_2906(mc.field_1724.field_7498.field_7763, invSlot, hotbar, class_1713.field_7791, mc.field_1724);
                invSlot = hotbar;
            }
            inv.field_7545 = hotbar;
            mc.field_1724.field_3944.method_52787(new class_2868(hotbar));
            sellPrice = price;
            sellKey = key(st);
            state = State.HOLD;
            wait = 15;
            return;
        }
        retryLater("Brak ceny dla Twoich potek.");
    }

    void hold(class_310 mc) {
        if (mc.field_1755 != null) return;
        class_1799 hand = mc.field_1724.method_6047();
        if (!isWanted(hand) || !key(hand).equals(sellKey)) {
            invSlot = 0;
            state = State.SELL;
            wait = 20;
            return;
        }
        mc.field_1724.field_3944.method_45730(String.format("ah sell %d", sellPrice));
        confirmClicks = 0;
        state = State.VERIFY;
        wait = 30;
    }

    void retryLater(String why) {
        msg(why + " Próbuję ponownie za 15 s.");
        state = State.REOPEN;
        wait = 300;
    }

    void verify(class_310 mc) {
        if (mc.field_1755 instanceof class_465 screen) {
            class_1703 h = screen.method_17577();
            boolean market = h.field_7761.size() >= 54
                    && h.method_7611(49).method_7677().method_31574(class_1802.field_8077);
            if (!market) {
                for (class_1735 slot : h.field_7761) {
                    if (slot.field_7871 == mc.field_1724.method_31548() || !slot.method_7681()) continue;
                    class_1799 st = slot.method_7677();
                    boolean green = st.method_31574(class_1802.field_8581) || st.method_31574(class_1802.field_8656)
                            || st.method_31574(class_1802.field_8839) || st.method_31574(class_1802.field_8120)
                            || st.method_31574(class_1802.field_19049) || st.method_31574(class_1802.field_19057)
                            || st.method_31574(class_1802.field_8131);
                    if (confirmClicks < 3 && (green || CONFIRM.matcher(st.method_7964().getString()).find())) {
                        confirmClicks++;
                        mc.field_1761.method_2906(h.field_7763, slot.field_7874, 0, class_1713.field_7790, mc.field_1724);
                        wait = 20;
                        return;
                    }
                }
            }
            mc.field_1724.method_7346();
        }
        if (mc.field_1724.method_31548().method_5438(invSlot).method_7909() instanceof class_1812) {
            retryLater("Nie udało się wystawić (limit ofert?).");
            return;
        }
        listed++;
        lastPrice[sellKey.contains("strength") ? STRENGTH : SPEED] = sellPrice;
        if (neededKeys(mc).isEmpty()) { goToChest("Nie masz już potek Siły II ani Szybkości II."); return; }
        state = State.REOPEN;
        wait = 100;
    }

    // ---------- potki i teksty ----------

    static boolean isWanted(class_1799 st) {
        if (!(st.method_7909() instanceof class_1812)) return false;
        class_1844 contents = st.method_57824(class_9334.field_49651);
        if (contents == null) return false;
        for (class_1293 e : contents.method_57397()) {
            if ((e.method_5579().equals(class_1294.field_5910) || e.method_5579().equals(class_1294.field_5904))
                    && e.method_5578() == 1) return true;
        }
        return false;
    }

    static int type(class_1799 st) {
        class_1844 contents = st.method_57824(class_9334.field_49651);
        for (class_1293 e : contents.method_57397()) {
            if (e.method_5579().equals(class_1294.field_5910) && e.method_5578() == 1) return STRENGTH;
        }
        return SPEED;
    }

    static Set<String> neededKeys(class_310 mc) {
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 36; i++) {
            class_1799 st = mc.field_1724.method_31548().method_5438(i);
            if (isWanted(st)) keys.add(key(st));
        }
        return keys;
    }

    static String key(class_1799 st) {
        List<String> effects = new ArrayList<>();
        class_1844 contents = st.method_57824(class_9334.field_49651);
        for (class_1293 e : contents.method_57397()) {
            effects.add(e.method_5579().method_55840() + " " + (e.method_5578() + 1) + " " + (e.method_5584() / 20) + "s");
        }
        Collections.sort(effects);
        return class_7923.field_41178.method_10221(st.method_7909()).method_12832().replace("splash_potion", "potion")
                + " " + effects;
    }

    static String lore(class_1799 st) {
        class_9290 lore = st.method_57824(class_9334.field_49632);
        if (lore == null) return "";
        StringBuilder b = new StringBuilder();
        for (class_2561 line : lore.comp_2400()) b.append(line.getString()).append('\n');
        return b.toString();
    }

    static long parsePrice(String text) {
        Matcher m = PRICE.matcher(text);
        if (!m.find()) return -1;
        String n = m.group(1).replaceAll("[ \u00a0]", "");
        String suffix = m.group(2);
        if (suffix == null && n.matches("\\d{1,3}([.,]\\d{3})+")) n = n.replaceAll("[.,]", "");
        double mult = suffix == null ? 1 : suffix.equalsIgnoreCase("k") ? 1000.0 : 1000000.0;
        try {
            return Math.round(Double.parseDouble(n.replace(',', '.')) * mult);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---------- komunikaty, dźwięki, HUD ----------

    void onMessage(class_2561 message, boolean overlay) {
        if (overlay) return;
        String text = message.getString().replaceAll("§.", "");
        if (SOLD.matcher(text).find()) {
            sold++;
            sound("entity.experience_orb.pickup", 1.0f);
        }
        Matcher m = PAYOUT.matcher(text);
        if (m.find()) earned += Math.max(0, parsePrice("Cena: " + m.group(1) + "$"));
    }

    static void sound(String id, float pitch) {
        class_746 player = class_310.method_1551().field_1724;
        if (player != null) player.method_5783(class_3414.method_47908(class_2960.method_60654(id)), 1.0f, pitch);
    }

    /** Zatrzymanie z powodu problemu: z dźwiękiem. */
    void stop(String why) {
        state = State.IDLE;
        msg(why);
        sound("block.note_block.bass", 0.6f);
    }

    void stopManual() {
        state = State.IDLE;
        msg("Zatrzymano.");
    }

    static void msg(String text) {
        class_746 player = class_310.method_1551().field_1724;
        if (player != null) player.method_7353(class_2561.method_43470("[AutoAH] " + text), false);
    }

    static String money(long v) {
        return String.format(Locale.US, "%,d", v).replace(',', ' ') + "$";
    }

    void hud(class_332 ctx) {
        class_310 mc = class_310.method_1551();
        if (mc.field_1690.field_1842) return;
        int x = 6, y = 6, w = 150, h = 116;
        long now = System.currentTimeMillis();
        ctx.method_25294(x, y, x + w, y + h, 0xD00B1A2E);
        // padający śnieg, rysowany pod tekstem
        for (int i = 0; i < 22; i++) {
            int sx = x + 3 + (i * 47) % (w - 7);
            int sy = y + 4 + (int) ((now / (60 + i % 4 * 25) + i * 31) % (h - 14));
            ctx.method_25294(sx, sy, sx + 1 + i % 2, sy + 1 + i % 2, 0x70FFFFFF);
        }
        // ramka
        ctx.method_25294(x - 1, y - 1, x + w + 1, y, 0xFF1E8F3E);
        ctx.method_25294(x - 1, y, x, y + h, 0xFFC62828);
        ctx.method_25294(x + w, y, x + w + 1, y + h, 0xFFC62828);
        // migające lampki na górze
        int[] bulbs = {0xFFFF3B3B, 0xFFFFD23B, 0xFF3BE36B, 0xFF3BB4FF};
        for (int i = 0; i < 15; i++) {
            int lx = x + 3 + i * 10;
            int c = bulbs[(int) ((i + now / 500) % bulbs.length)];
            ctx.method_25294(lx + 1, y, lx + 3, y + 2, 0xFF555555);
            ctx.method_25294(lx, y + 2, lx + 4, y + 5, c);
        }
        // choinka z gwiazdką
        ctx.method_25294(x + 10, y + 7, x + 12, y + 9, 0xFFFFD23B);
        for (int i = 0; i < 4; i++) {
            ctx.method_25294(x + 9 - i, y + 9 + i * 2, x + 13 + i, y + 11 + i * 2, 0xFF2EAD4B);
        }
        ctx.method_25294(x + 10, y + 17, x + 12, y + 19, 0xFF8D5A2B);
        // laska cukrowa jako separator i dolna krawędź
        for (int px = 0; px < w; px += 6) {
            int c = px / 6 % 2 == 0 ? 0xFFC62828 : 0xFFF5F5F5;
            ctx.method_25294(x + px, y + 20, x + Math.min(px + 6, w), y + 21, c);
            ctx.method_25294(x + px, y + h - 2, x + Math.min(px + 6, w), y + h, c);
        }
        String status = switch (state) {
            case IDLE -> "Wyłączony";
            case CHEST_OPEN, CHEST_TAKE -> "Skrzynia";
            case REOPEN -> "Czeka";
            case SORT, SCAN -> "Skanuje";
            default -> "Wystawia";
        };
        int color = state == State.IDLE ? 0xFFFF5555 : state == State.REOPEN ? 0xFFFFFF55 : 0xFF55FF55;
        ctx.method_25303(mc.field_1772, "AutoAH", x + 19, y + 9, 0xFFFFAA00);
        ctx.method_25303(mc.field_1772, status, x + w - 6 - mc.field_1772.method_1727(status), y + 9, color);
        long secs = runTicks / 20;
        long perHour = runTicks < 20 ? 0 : earned * 72000 / runTicks;
        row(ctx, mc, y + 24, "Wystawione", String.valueOf(listed), 0xFFFFFFFF);
        row(ctx, mc, y + 35, "Sprzedane", String.valueOf(sold), 0xFF55FFFF);
        row(ctx, mc, y + 46, "Zarobione", money(earned), 0xFF55FF55);
        row(ctx, mc, y + 57, "Na godzinę", money(perHour), 0xFF55FF55);
        row(ctx, mc, y + 68, "Czas", String.format("%d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60), 0xFFFFFFFF);
        for (int t = 0; t < 2; t++) {
            row(ctx, mc, y + 79 + 11 * t, NAMES[t], lastPrice[t] < 0 ? "-" : money(lastPrice[t]), 0xFFFFFFFF);
        }
        String wish = "Szczęśliwego 2027!";
        ctx.method_25303(mc.field_1772, wish, x + (w - mc.field_1772.method_1727(wish)) / 2, y + 102,
                bulbs[(int) (now / 700 % bulbs.length)]);
    }

    static void row(class_332 ctx, class_310 mc, int y, String label, String value, int color) {
        ctx.method_25303(mc.field_1772, label, 12, y, 0xFFAAAAAA);
        ctx.method_25303(mc.field_1772, value, 150 - mc.field_1772.method_1727(value), y, color);
    }
}
