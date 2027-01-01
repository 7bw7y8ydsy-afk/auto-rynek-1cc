package pl.autoah;

import net.minecraft.*;

/** Okienko z listą graczy, których oferty są pomijane. */
class IgnoreScreen extends class_437 {
    static final int PER_PAGE = 5;
    final AutoAh mod;
    class_342 input;
    int page;

    IgnoreScreen(AutoAh mod) {
        super(class_2561.method_43470("AutoAH: pomijani gracze"));
        this.mod = mod;
    }

    @Override
    protected void method_25426() {
        int left = field_22789 / 2 - 100;
        String typed = input == null ? "" : input.method_1882();
        input = new class_342(field_22793, left, 40, 140, 20, class_2561.method_43470("Nick"));
        input.method_1880(32);
        input.method_1852(typed);
        method_37063(input);
        button("Dodaj", left + 145, 40, 55, () -> {
            if (mod.addIgnored(input.method_1882())) {
                mod.save();
                input.method_1852("");
                page = (mod.ignored.size() - 1) / PER_PAGE;
                refresh();
            }
        });

        int pageCount = Math.max(1, (mod.ignored.size() + PER_PAGE - 1) / PER_PAGE);
        page = Math.min(page, pageCount - 1);
        for (int row = 0; row < PER_PAGE; row++) {
            int index = page * PER_PAGE + row;
            if (index >= mod.ignored.size()) break;
            button("Usuń", left + 145, 68 + row * 22, 55, () -> {
                mod.ignored.remove(index);
                mod.save();
                refresh();
            });
        }
        if (pageCount > 1) {
            button("<", left, 182, 20, () -> { page = (page + pageCount - 1) % pageCount; refresh(); });
            button(">", left + 180, 182, 20, () -> { page = (page + 1) % pageCount; refresh(); });
        }
        button("Zamknij", left + 50, 182, 100, this::method_25419);
    }

    void button(String label, int x, int y, int width, Runnable action) {
        method_37063(class_4185.method_46430(class_2561.method_43470(label), b -> action.run())
                .method_46434(x, y, width, 20).method_46431());
    }

    void refresh() {
        method_41843();
    }

    @Override
    public void method_25394(class_332 ctx, int mouseX, int mouseY, float delta) {
        super.method_25394(ctx, mouseX, mouseY, delta);
        int left = field_22789 / 2 - 100;
        ctx.method_25303(field_22793, "Wpisz nick gracza do pomijania:", left, 26, 0xFFFFAA00);
        if (mod.ignored.isEmpty()) ctx.method_25303(field_22793, "Lista jest pusta.", left, 74, 0xFFAAAAAA);
        for (int row = 0; row < PER_PAGE; row++) {
            int index = page * PER_PAGE + row;
            if (index >= mod.ignored.size()) break;
            ctx.method_25303(field_22793, mod.ignored.get(index), left, 74 + row * 22, 0xFFFFFFFF);
        }
    }
}
