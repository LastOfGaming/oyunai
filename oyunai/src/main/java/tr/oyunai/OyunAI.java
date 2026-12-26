package tr.oyunai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Oyun içi yapay zeka yardımcısı. Sadece sen görürsün: komutlar istemcide kalır, cevaplar yerel sohbete yazılır.
 * Bulut (Gemini / Claude / OpenAI uyumlu) ve yerel (Ollama) model, tarif paneli, oyuncu sohbet kaydı.
 */
public class OyunAI implements ClientModInitializer {

    static final Gson GSON = new Gson();
    static final Map<String, String> cfg = new LinkedHashMap<>();
    static final Set<String> tracked = new LinkedHashSet<>();
    static final List<String[]> hist = new ArrayList<>();
    static final Pattern TARIF = Pattern.compile("\\[\\[\\s*tarif\\s*:\\s*([A-Za-z0-9_:./ -]+?)\\s*\\]\\]");
    static volatile boolean pending = false;
    static Panel panel;
    static Map<String, List<JsonObject>> idx;
    static String piglinCache;

    static class ApiEx extends Exception {
        final int code;
        ApiEx(int code, String m) { super(m); this.code = code; }
    }

    static class Rcp {
        String label;
        int kind;                       // 0 = 3x3 ızgara, 1/2 = sadece dolu hücreler
        List<Item>[] cells;
        Item result;
        int count = 1;
        @SuppressWarnings("unchecked")
        Rcp() { cells = (List<Item>[]) new List[9]; }
    }

    static class Panel {
        List<Rcp> list = new ArrayList<>();
        long start = System.currentTimeMillis();
    }

    // ---------------------------------------------------------------- başlangıç

    @Override
    public void onInitializeClient() {
        load();
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            if (!overlay) maybeLog(msg.getString());
        });
        ClientReceiveMessageEvents.CHAT.register((msg, signed, sender, params, ts) -> maybeLog(msg.getString()));
        HudRenderCallback.EVENT.register((ctx, tc) -> render(ctx));
        ClientCommandRegistrationCallback.EVENT.register((d, ra) -> {
            d.register(root("ai"));
            d.register(root("yz"));
        });
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> root(String name) {
        return ClientCommandManager.literal(name)
                .executes(c -> { help(); return 1; })
                .then(ClientCommandManager.literal("tarif")
                        .then(ClientCommandManager.argument("esya", StringArgumentType.greedyString()).executes(c -> {
                            showRecipe(StringArgumentType.getString(c, "esya"), true); return 1;
                        })))
                .then(ClientCommandManager.literal("sifirla").executes(c -> {
                    hist.clear(); chat("§7[AI] Konuşma hafızası silindi."); return 1;
                }))
                .then(ClientCommandManager.literal("yukle").executes(c -> {
                    load(); chat("§7[AI] Ayar dosyası yeniden okundu."); return 1;
                }))
                .then(ClientCommandManager.literal("durum").executes(c -> { durum(); return 1; }))
                .then(ClientCommandManager.literal("saglayici")
                        .then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                            String v = StringArgumentType.getString(c, "ad").toLowerCase(Locale.ROOT);
                            if (!Set.of("gemini", "anthropic", "openai", "ollama").contains(v)) {
                                chat("§c[AI] Seçenekler: gemini, anthropic, openai, ollama"); return 0;
                            }
                            cfg.put("saglayici", v); save(); chat("§7[AI] Ana sağlayıcı: " + v); return 1;
                        })))
                .then(ClientCommandManager.literal("yedek")
                        .then(ClientCommandManager.argument("ad", StringArgumentType.word()).executes(c -> {
                            String v = StringArgumentType.getString(c, "ad").toLowerCase(Locale.ROOT);
                            if (!Set.of("gemini", "anthropic", "openai", "ollama", "yok").contains(v)) {
                                chat("§c[AI] Seçenekler: gemini, anthropic, openai, ollama, yok"); return 0;
                            }
                            cfg.put("yedek", v); save(); chat("§7[AI] Yedek sağlayıcı: " + v); return 1;
                        })))
                .then(ClientCommandManager.literal("model")
                        .then(ClientCommandManager.argument("ad", StringArgumentType.greedyString()).executes(c -> {
                            String p = cfg.get("saglayici");
                            cfg.put("model_" + p, StringArgumentType.getString(c, "ad").trim()); save();
                            chat("§7[AI] " + p + " modeli: " + cfg.get("model_" + p)); return 1;
                        })))
                .then(ClientCommandManager.literal("internet")
                        .then(ClientCommandManager.literal("ac").executes(c -> {
                            cfg.put("internet", "true"); save(); chat("§7[AI] İnternette arama açık (Gemini ve Claude'da çalışır)."); return 1;
                        }))
                        .then(ClientCommandManager.literal("kapat").executes(c -> {
                            cfg.put("internet", "false"); save(); chat("§7[AI] İnternette arama kapalı."); return 1;
                        })))
                .then(ClientCommandManager.literal("kayit")
                        .then(ClientCommandManager.literal("ekle")
                                .then(ClientCommandManager.argument("oyuncu", StringArgumentType.word()).executes(c -> {
                                    String n = clean(StringArgumentType.getString(c, "oyuncu"));
                                    if (n.isEmpty()) return 0;
                                    tracked.add(n); saveTracked(); save();
                                    chat("§7[AI] " + n + " sohbeti kaydedilecek (dosya: config/oyunai/kayit/" + n + ".txt)."); return 1;
                                })))
                        .then(ClientCommandManager.literal("cikar")
                                .then(ClientCommandManager.argument("oyuncu", StringArgumentType.word()).executes(c -> {
                                    String n = clean(StringArgumentType.getString(c, "oyuncu"));
                                    tracked.remove(n); saveTracked(); save();
                                    chat("§7[AI] " + n + " kaydı durduruldu (eski kayıt dosyası silinmedi)."); return 1;
                                })))
                        .then(ClientCommandManager.literal("liste").executes(c -> {
                            chat("§7[AI] Kaydedilen oyuncular: " + (tracked.isEmpty() ? "yok" : String.join(", ", tracked))); return 1;
                        }))
                        .then(ClientCommandManager.literal("oku")
                                .then(ClientCommandManager.argument("oyuncu", StringArgumentType.word())
                                        .executes(c -> { oku(StringArgumentType.getString(c, "oyuncu"), 10); return 1; })
                                        .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 50)).executes(c -> {
                                            oku(StringArgumentType.getString(c, "oyuncu"), IntegerArgumentType.getInteger(c, "n")); return 1;
                                        })))))
                .then(ClientCommandManager.literal("ozet")
                        .then(ClientCommandManager.argument("oyuncu", StringArgumentType.word()).executes(c -> {
                            ozet(StringArgumentType.getString(c, "oyuncu")); return 1;
                        })))
                .then(ClientCommandManager.argument("soru", StringArgumentType.greedyString()).executes(c -> {
                    ask(StringArgumentType.getString(c, "soru"), true); return 1;
                }));
    }

    static void help() {
        chat("§b[AI] §fKullanım: §e/ai <soru>§f (kısayol /yz)");
        chat("§7/ai tarif <eşya> · /ai sifirla · /ai durum · /ai yukle");
        chat("§7/ai saglayici gemini|anthropic|openai|ollama · /ai yedek <ad|yok> · /ai model <ad>");
        chat("§7/ai internet ac|kapat");
        chat("§7/ai kayit ekle|cikar <oyuncu> · /ai kayit liste · /ai kayit oku <oyuncu> [n] · /ai ozet <oyuncu>");
    }

    static void durum() {
        String p = cfg.get("saglayici");
        chat("§b[AI] §fAna: §e" + p + " §f(" + cfg.get("model_" + p) + ")  Yedek: §e" + cfg.get("yedek"));
        chat("§7İnternet araması: " + cfg.get("internet") + " · Anahtarlar: gemini="
                + yn("anahtar_gemini") + " anthropic=" + yn("anahtar_anthropic") + " openai=" + yn("anahtar_openai"));
        chat("§7Kayıt: " + (tracked.isEmpty() ? "yok" : String.join(", ", tracked)) + " · Hafıza: " + hist.size() / 2 + " tur");
    }

    static String yn(String k) { String v = cfg.get(k); return (v != null && !v.isBlank()) ? "var" : "yok"; }

    // ---------------------------------------------------------------- ayar dosyası

    static Path dir() { return FabricLoader.getInstance().getConfigDir().resolve("oyunai"); }
    static Path file() { return FabricLoader.getInstance().getConfigDir().resolve("oyunai.txt"); }

    static void defaults() {
        cfg.clear();
        cfg.put("saglayici", "gemini");
        cfg.put("yedek", "ollama");
        cfg.put("internet", "true");
        cfg.put("model_gemini", "gemini-flash-latest");
        cfg.put("model_anthropic", "claude-haiku-5-5");
        cfg.put("model_openai", "gpt-4o-mini");
        cfg.put("model_ollama", "llama3.2");
        cfg.put("url_openai", "https://api.openai.com/v1");
        cfg.put("url_ollama", "http://localhost:11434");
        cfg.put("anahtar_gemini", "");
        cfg.put("anahtar_anthropic", "");
        cfg.put("anahtar_openai", "");
        cfg.put("kayit", "");
    }

    static void load() {
        defaults();
        try {
            if (Files.exists(file())) {
                for (String l : Files.readAllLines(file())) {
                    l = l.trim();
                    if (l.isEmpty() || l.startsWith("#") || !l.contains("=")) continue;
                    String k = l.substring(0, l.indexOf('=')).trim();
                    String v = l.substring(l.indexOf('=') + 1).trim();
                    if (cfg.containsKey(k)) cfg.put(k, v);
                }
            }
        } catch (IOException ignored) {
        }
        tracked.clear();
        for (String n : cfg.get("kayit").split(",")) { n = clean(n); if (!n.isEmpty()) tracked.add(n.toLowerCase(Locale.ROOT)); }
        if (!Files.exists(file())) save();
    }

    static void saveTracked() { cfg.put("kayit", String.join(",", tracked)); }

    static void save() {
        try {
            List<String> L = new ArrayList<>();
            L.add("# Oyun AI ayarları. Anahtarları buraya yaz, kimseyle paylaşma, GitHub'a yükleme.");
            L.add("# saglayici/yedek: gemini | anthropic | openai | ollama (yedek: yok da olur)");
            for (Map.Entry<String, String> e : cfg.entrySet()) L.add(e.getKey() + "=" + e.getValue());
            Files.write(file(), L);
        } catch (IOException ignored) {
        }
    }

    static String clean(String s) { return s == null ? "" : s.replaceAll("[^A-Za-z0-9_]", ""); }

    // ---------------------------------------------------------------- sohbet çıkışı

    static void chat(String legacy) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.inGameHud == null) return;
        mc.inGameHud.getChatHud().addMessage(Text.literal(legacy));
    }

    static String strip(String s) {
        return s.replace("**", "").replace("__", "").replace("`", "")
                .replaceAll("(?m)^#+\\s*", "").replaceAll("(?m)^\\s*[-*]\\s+", "• ").trim();
    }

    // ---------------------------------------------------------------- soru sorma

    static String systemPrompt(MinecraftClient mc) {
        boolean net = "true".equals(cfg.get("internet"));
        String dim = "?", held = "boş";
        try {
            if (mc.world != null) dim = mc.world.getRegistryKey().getValue().getPath();
            if (mc.player != null && !mc.player.getMainHandStack().isEmpty())
                held = Registries.ITEM.getId(mc.player.getMainHandStack().getItem()).toString();
        } catch (RuntimeException ignored) {
        }
        return "Sen oyuncunun Minecraft Java Edition (sürüm 1.21.6) yardımcısısın. Sadece oyuncu seni görüyor. "
                + "Türkçe, kısa ve net yaz: en fazla 6 kısa satır. Markdown kullanma (yıldız, diyez, kod bloğu yok). "
                + "Oyunla ilgili her şeyi cevapla: craft, eşya edinme, mob, köylü ve piglin takasları, redstone, büyü, biyom, komut. "
                + "Hesap istenirse (stack, kaç sandık, oran, koordinat dönüşümü) işlemi kısaca göster. "
                + "Bir eşyanın craft, fırın veya taş kesici tarifi sorulursa ya da göstermek faydalıysa cevabın sonuna tam olarak "
                + "[[tarif:minecraft:esya_id]] yaz (id İngilizce, snake_case, en fazla bir tane). Oyun bu etiketi ekranda görsel tarife çevirir. "
                + "Emin olmadığın bilgiyi uydurma, emin olmadığını söyle. "
                + (net ? "Güncel veya emin olmadığın konularda internette ara. " : "")
                + "\nOyuncu durumu: boyut=" + dim + ", elindeki=" + held + "."
                + piglin();
    }

    static void ask(String q, boolean keep) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (pending) { chat("§e[AI] Önceki soru hâlâ cevaplanıyor…"); return; }
        pending = true;
        final String sys = systemPrompt(mc);
        final List<String[]> msgs = new ArrayList<>(hist);
        msgs.add(new String[]{"user", q});
        final String prim = cfg.get("saglayici"), back = cfg.get("yedek");
        if (keep) chat("§7> " + q);
        Thread t = new Thread(() -> {
            String ans = null, err = null;
            boolean usedBack = false;
            try {
                ans = call(prim, sys, msgs);
            } catch (Exception e) {
                err = msg(e);
                if (back != null && !back.isBlank() && !back.equals("yok") && !back.equals(prim)) {
                    try {
                        ans = call(back, sys, msgs);
                        usedBack = true;
                        err = null;
                    } catch (Exception e2) {
                        err = err + "  |  yedek (" + back + "): " + msg(e2);
                    }
                }
            }
            final String fa = ans, fe = err;
            final boolean ub = usedBack;
            mc.execute(() -> { pending = false; deliver(q, fa, fe, ub, keep); });
        }, "oyunai-http");
        t.setDaemon(true);
        t.start();
    }

    static void deliver(String q, String ans, String err, boolean ub, boolean keep) {
        if (err != null) { chat("§c[AI] " + err); return; }
        if (ans == null || ans.isBlank()) { chat("§c[AI] Boş cevap geldi."); return; }
        if (keep) {
            hist.add(new String[]{"user", q});
            hist.add(new String[]{"assistant", ans});
            while (hist.size() > 16) { hist.remove(0); hist.remove(0); }
        }
        String first = null;
        Matcher m = TARIF.matcher(ans);
        while (m.find()) if (first == null) first = m.group(1);
        String shown = strip(TARIF.matcher(ans).replaceAll(""));
        if (shown.length() > 1800) shown = shown.substring(0, 1800) + "…";
        for (String line : shown.split("\n")) if (!line.isBlank()) chat("§b[AI] §f" + line.trim());
        if (ub) chat("§7(yedek model kullanıldı)");
        if (first != null) showRecipe(first, false);
    }

    static String msg(Exception e) {
        if (e instanceof ApiEx) return e.getMessage();
        if (e instanceof IOException) return "Bağlantı hatası, internet yok olabilir (" + e.getClass().getSimpleName() + ")";
        return "Hata: " + e.getClass().getSimpleName() + (e.getMessage() != null ? " " + e.getMessage() : "");
    }

    // ---------------------------------------------------------------- sağlayıcılar

    static String call(String prov, String sys, List<String[]> m) throws Exception {
        boolean net = "true".equals(cfg.get("internet"));
        return switch (prov == null ? "" : prov) {
            case "gemini" -> gemini(sys, m, net);
            case "anthropic" -> anthropic(sys, m, net);
            case "openai" -> openai(sys, m);
            case "ollama" -> ollama(sys, m);
            default -> throw new ApiEx(-1, "Bilinmeyen sağlayıcı: " + prov);
        };
    }

    static String need(String k, String ad) throws ApiEx {
        String v = cfg.get(k);
        if (v == null || v.isBlank()) throw new ApiEx(-1, ad + " anahtarı yok. config/oyunai.txt dosyasındaki " + k + " satırına yaz, sonra /ai yukle");
        return v.trim();
    }

    static JsonObject obj(String k, String v) { JsonObject o = new JsonObject(); o.addProperty(k, v); return o; }

    static String gemini(String sys, List<String[]> m, boolean net) throws Exception {
        String key = need("anahtar_gemini", "Gemini");
        JsonObject body = new JsonObject();
        JsonObject si = new JsonObject();
        JsonArray sp = new JsonArray();
        sp.add(obj("text", sys));
        si.add("parts", sp);
        body.add("systemInstruction", si);
        JsonArray cs = new JsonArray();
        for (String[] x : m) {
            JsonObject c = new JsonObject();
            c.addProperty("role", x[0].equals("user") ? "user" : "model");
            JsonArray ps = new JsonArray();
            ps.add(obj("text", x[1]));
            c.add("parts", ps);
            cs.add(c);
        }
        body.add("contents", cs);
        if (net) {
            JsonArray tools = new JsonArray();
            JsonObject t = new JsonObject();
            t.add("google_search", new JsonObject());
            tools.add(t);
            body.add("tools", tools);
        }
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + cfg.get("model_gemini") + ":generateContent";
        String r = post(url, Map.of("x-goog-api-key", key), body.toString(), 90);
        JsonObject j = JsonParser.parseString(r).getAsJsonObject();
        JsonArray cand = j.has("candidates") ? j.getAsJsonArray("candidates") : null;
        if (cand == null || cand.size() == 0) throw new ApiEx(0, "Boş cevap (içerik engellenmiş olabilir)");
        JsonObject content = cand.get(0).getAsJsonObject().has("content") ? cand.get(0).getAsJsonObject().getAsJsonObject("content") : null;
        if (content == null || !content.has("parts")) throw new ApiEx(0, "Boş cevap geldi");
        StringBuilder sb = new StringBuilder();
        for (JsonElement p : content.getAsJsonArray("parts")) {
            JsonObject po = p.getAsJsonObject();
            if (po.has("text")) sb.append(po.get("text").getAsString());
        }
        return sb.toString().trim();
    }

    static String anthropic(String sys, List<String[]> m, boolean net) throws Exception {
        String key = need("anahtar_anthropic", "Anthropic");
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.get("model_anthropic"));
        body.addProperty("max_tokens", 1024);
        body.addProperty("system", sys);
        JsonArray ms = new JsonArray();
        for (String[] x : m) {
            JsonObject o = new JsonObject();
            o.addProperty("role", x[0]);
            o.addProperty("content", x[1]);
            ms.add(o);
        }
        body.add("messages", ms);
        if (net) {
            JsonArray tools = new JsonArray();
            JsonObject t = new JsonObject();
            t.addProperty("type", "web_search_20250305");
            t.addProperty("name", "web_search");
            t.addProperty("max_uses", 3);
            tools.add(t);
            body.add("tools", tools);
        }
        Map<String, String> h = new HashMap<>();
        h.put("x-api-key", key);
        h.put("anthropic-version", "2023-06-01");
        String r = post("https://api.anthropic.com/v1/messages", h, body.toString(), 120);
        JsonObject j = JsonParser.parseString(r).getAsJsonObject();
        StringBuilder sb = new StringBuilder();
        if (j.has("content")) for (JsonElement e : j.getAsJsonArray("content")) {
            JsonObject b = e.getAsJsonObject();
            if (b.has("type") && b.get("type").getAsString().equals("text") && b.has("text")) sb.append(b.get("text").getAsString());
        }
        return sb.toString().trim();
    }

    static JsonArray chatMsgs(String sys, List<String[]> m) {
        JsonArray ms = new JsonArray();
        JsonObject s = new JsonObject();
        s.addProperty("role", "system");
        s.addProperty("content", sys);
        ms.add(s);
        for (String[] x : m) {
            JsonObject o = new JsonObject();
            o.addProperty("role", x[0]);
            o.addProperty("content", x[1]);
            ms.add(o);
        }
        return ms;
    }

    static String openai(String sys, List<String[]> m) throws Exception {
        String key = cfg.get("anahtar_openai");
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.get("model_openai"));
        body.add("messages", chatMsgs(sys, m));
        Map<String, String> h = new HashMap<>();
        if (key != null && !key.isBlank()) h.put("Authorization", "Bearer " + key.trim());
        String base = cfg.get("url_openai").replaceAll("/+$", "");
        String r = post(base + "/chat/completions", h, body.toString(), 90);
        JsonObject j = JsonParser.parseString(r).getAsJsonObject();
        JsonArray ch = j.getAsJsonArray("choices");
        if (ch == null || ch.size() == 0) throw new ApiEx(0, "Boş cevap geldi");
        return ch.get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString().trim();
    }

    static String ollama(String sys, List<String[]> m) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.get("model_ollama"));
        body.add("messages", chatMsgs(sys, m));
        body.addProperty("stream", false);
        String base = cfg.get("url_ollama").replaceAll("/+$", "");
        try {
            String r = post(base + "/api/chat", new HashMap<>(), body.toString(), 180);
            JsonObject j = JsonParser.parseString(r).getAsJsonObject();
            return j.getAsJsonObject("message").get("content").getAsString().trim();
        } catch (java.net.ConnectException e) {
            throw new ApiEx(0, "Ollama çalışmıyor ya da kurulu değil (" + base + ")");
        }
    }

    static String post(String url, Map<String, String> headers, String body, int timeoutSec) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000);
        c.setReadTimeout(timeoutSec * 1000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        try (OutputStream os = c.getOutputStream()) { os.write(body.getBytes(StandardCharsets.UTF_8)); }
        int code = c.getResponseCode();
        InputStream is = code / 100 == 2 ? c.getInputStream() : c.getErrorStream();
        String s = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (code / 100 != 2) {
            String shortMsg = s;
            try {
                JsonObject j = JsonParser.parseString(s).getAsJsonObject();
                if (j.has("error")) {
                    JsonElement er = j.get("error");
                    if (er.isJsonObject() && er.getAsJsonObject().has("message")) shortMsg = er.getAsJsonObject().get("message").getAsString();
                    else if (er.isJsonPrimitive()) shortMsg = er.getAsString();
                }
            } catch (RuntimeException ignored) {
            }
            if (shortMsg.length() > 180) shortMsg = shortMsg.substring(0, 180) + "…";
            String pre = code == 401 || code == 403 ? "Anahtar reddedildi (" + code + "): "
                    : code == 429 ? "İstek limiti doldu, biraz bekle (429): " : "API hatası " + code + ": ";
            throw new ApiEx(code, pre + shortMsg);
        }
        return s;
    }

    // ---------------------------------------------------------------- piglin takas verisi

    static String piglin() {
        if (piglinCache != null) return piglinCache;
        piglinCache = "";
        try {
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer("minecraft");
            if (mc.isEmpty()) return piglinCache;
            Optional<Path> p = mc.get().findPath("data/minecraft/loot_table/gameplay/piglin_bartering.json");
            if (p.isEmpty()) return piglinCache;
            JsonObject j = JsonParser.parseString(Files.readString(p.get())).getAsJsonObject();
            StringBuilder sb = new StringBuilder("\nPiglin takas havuzu (oyun verisi; oyuncu altın külçe verir; parantez içi ağırlık): ");
            for (JsonElement pe : j.getAsJsonArray("pools")) {
                for (JsonElement ee : pe.getAsJsonObject().getAsJsonArray("entries")) {
                    JsonObject e = ee.getAsJsonObject();
                    String name = e.has("name") ? e.get("name").getAsString().replace("minecraft:", "") : "?";
                    int w = e.has("weight") ? e.get("weight").getAsInt() : 1;
                    String cnt = "";
                    if (e.has("functions")) for (JsonElement fe : e.getAsJsonArray("functions")) {
                        JsonObject f = fe.getAsJsonObject();
                        if (f.has("count")) {
                            JsonElement ce = f.get("count");
                            if (ce.isJsonPrimitive()) cnt = " x" + ce.getAsString();
                            else if (ce.getAsJsonObject().has("min")) cnt = " x" + ce.getAsJsonObject().get("min") + "-" + ce.getAsJsonObject().get("max");
                        }
                    }
                    sb.append(name).append(cnt).append(" (").append(w).append("), ");
                }
            }
            piglinCache = sb.toString();
        } catch (Exception ignored) {
        }
        return piglinCache;
    }

    // ---------------------------------------------------------------- tarifler

    static synchronized String loadIndex() {
        if (idx != null) return null;
        Map<String, List<JsonObject>> m = new HashMap<>();
        int n = 0;
        try {
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer("minecraft");
            Optional<Path> dir = mc.isPresent() ? mc.get().findPath("data/minecraft/recipe") : Optional.empty();
            if (dir.isPresent()) {
                try (Stream<Path> s = Files.walk(dir.get())) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        if (!p.toString().endsWith(".json")) continue;
                        try {
                            JsonObject j = JsonParser.parseString(Files.readString(p)).getAsJsonObject();
                            String rid = resultId(j);
                            if (rid == null) continue;
                            m.computeIfAbsent(rid, k -> new ArrayList<>()).add(j);
                            n++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        idx = m;
        return n == 0 ? "Tarif verisi oyun dosyasında bulunamadı" : null;
    }

    static String resultId(JsonObject j) {
        if (!j.has("result")) return null;
        JsonElement re = j.get("result");
        if (re.isJsonPrimitive()) return re.getAsString();
        JsonObject ro = re.getAsJsonObject();
        if (ro.has("id")) return ro.get("id").getAsString();
        if (ro.has("item")) return ro.get("item").getAsString();
        return null;
    }

    static List<JsonObject> recipesFor(String id) {
        loadIndex();
        List<JsonObject> l = idx.get(id);
        if (l != null && !l.isEmpty()) return l;
        // yedek: tarif dosyası eşya adıyla aynıysa doğrudan oku
        List<JsonObject> out = new ArrayList<>();
        try {
            String name = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
            Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer("minecraft");
            if (mc.isPresent()) {
                Optional<Path> p = mc.get().findPath("data/minecraft/recipe/" + name + ".json");
                if (p.isPresent()) out.add(JsonParser.parseString(Files.readString(p.get())).getAsJsonObject());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static List<Item> ing(JsonElement e) {
        List<Item> out = new ArrayList<>();
        if (e == null || e.isJsonNull()) return out;
        if (e.isJsonArray()) { for (JsonElement x : e.getAsJsonArray()) out.addAll(ing(x)); return out; }
        String s = null;
        if (e.isJsonPrimitive()) s = e.getAsString();
        else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("item")) s = o.get("item").getAsString();
            else if (o.has("tag")) s = "#" + o.get("tag").getAsString();
        }
        if (s == null) return out;
        if (s.startsWith("#")) {
            Identifier id = Identifier.tryParse(s.substring(1));
            if (id != null) {
                var t = Registries.ITEM.getOptional(TagKey.of(RegistryKeys.ITEM, id));
                if (t.isPresent()) for (var en : t.get()) out.add(en.value());
            }
        } else {
            Identifier id = Identifier.tryParse(s);
            if (id != null && Registries.ITEM.containsId(id)) out.add(Registries.ITEM.get(id));
        }
        return out;
    }

    static void put(Rcp r, int cell, JsonElement e) {
        List<Item> l = ing(e);
        if (l.isEmpty()) l.add(Items.BARRIER);
        r.cells[cell] = l;
    }

    static Rcp parse(JsonObject j) {
        try {
            String type = j.get("type").getAsString().replace("minecraft:", "");
            String rid = resultId(j);
            if (rid == null) return null;
            Identifier rId = Identifier.tryParse(rid);
            if (rId == null || !Registries.ITEM.containsId(rId)) return null;
            Rcp r = new Rcp();
            r.result = Registries.ITEM.get(rId);
            if (j.get("result").isJsonObject() && j.getAsJsonObject("result").has("count")) r.count = j.getAsJsonObject("result").get("count").getAsInt();
            switch (type) {
                case "crafting_shaped" -> {
                    r.label = "Çalışma masası (şekilli)";
                    JsonObject key = j.getAsJsonObject("key");
                    JsonArray pat = j.getAsJsonArray("pattern");
                    for (int row = 0; row < pat.size() && row < 3; row++) {
                        String line = pat.get(row).getAsString();
                        for (int col = 0; col < line.length() && col < 3; col++) {
                            String ch = String.valueOf(line.charAt(col));
                            if (ch.equals(" ") || !key.has(ch)) continue;
                            put(r, row * 3 + col, key.get(ch));
                        }
                    }
                }
                case "crafting_shapeless" -> {
                    r.label = "Çalışma masası (şekilsiz)";
                    JsonArray a = j.getAsJsonArray("ingredients");
                    for (int i = 0; i < a.size() && i < 9; i++) put(r, i, a.get(i));
                }
                case "crafting_transmute" -> {
                    r.label = "Çalışma masası";
                    put(r, 0, j.get("input"));
                    put(r, 1, j.get("material"));
                }
                case "smelting", "blasting", "smoking", "campfire_cooking" -> {
                    r.kind = 1;
                    r.label = switch (type) {
                        case "smelting" -> "Fırın";
                        case "blasting" -> "Yüksek fırın";
                        case "smoking" -> "Dumanlı fırın";
                        default -> "Kamp ateşi";
                    };
                    put(r, 4, j.get("ingredient"));
                }
                case "stonecutting" -> {
                    r.kind = 1;
                    r.label = "Taş kesici";
                    put(r, 4, j.get("ingredient"));
                }
                case "smithing_transform" -> {
                    r.kind = 2;
                    r.label = "Demirci masası";
                    put(r, 3, j.get("template"));
                    put(r, 4, j.get("base"));
                    put(r, 5, j.get("addition"));
                }
                default -> { return null; }
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    static Item findItem(String q) {
        q = q.trim();
        if (q.isEmpty()) return null;
        String idq = q.toLowerCase(Locale.ROOT).replace(' ', '_');
        Identifier id = Identifier.tryParse(idq.contains(":") ? idq : "minecraft:" + idq);
        if (id != null && Registries.ITEM.containsId(id)) {
            Item it = Registries.ITEM.get(id);
            if (it != Items.AIR) return it;
        }
        Locale tr = Locale.forLanguageTag("tr");
        String lq = q.toLowerCase(tr);
        Item contains = null;
        for (Item it : Registries.ITEM) {
            if (it == Items.AIR) continue;
            String n = new ItemStack(it).getName().getString().toLowerCase(tr);
            if (n.equals(lq)) return it;
            if (contains == null && n.contains(lq)) contains = it;
        }
        return contains;
    }

    static void showRecipe(String q, boolean verbose) {
        Item it = findItem(q);
        if (it == null) { if (verbose) chat("§c[AI] Eşya bulunamadı: " + q); return; }
        String id = Registries.ITEM.getId(it).toString();
        List<JsonObject> raw = recipesFor(id);
        Panel p = new Panel();
        for (JsonObject j : raw) {
            Rcp r = parse(j);
            if (r != null) p.list.add(r);
            if (p.list.size() >= 6) break;
        }
        if (p.list.isEmpty()) {
            if (verbose) {
                String err = idx == null || idx.isEmpty() ? loadIndex() : null;
                chat("§e[AI] " + (err != null ? err : "Bu eşyanın craft, fırın ya da taş kesici tarifi yok (doğada bulunur ya da başka yolla elde edilir)."));
            }
            return;
        }
        panel = p;
    }

    // ---------------------------------------------------------------- tarif paneli ve HUD

    static void render(DrawContext ctx) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return;
        if (pending) ctx.drawTextWithShadow(mc.textRenderer, Text.literal("AI düşünüyor…"), 10, 32, 0xFF55FFFF);
        Panel p = panel;
        if (p == null) return;
        long now = System.currentTimeMillis();
        if (now - p.start > 25000) { panel = null; return; }
        int ri = (int) ((now - p.start) / 3500) % p.list.size();
        Rcp r = p.list.get(ri);
        int W = 140, H = 104;
        int x = mc.getWindow().getScaledWidth() - W - 8, y = 40;
        ctx.fill(x, y, x + W, y + H, 0xDD101018);
        ctx.fill(x, y, x + W, y + 1, 0xFF5577FF);
        ctx.fill(x, y + H - 1, x + W, y + H, 0xFF5577FF);
        ctx.fill(x, y, x + 1, y + H, 0xFF5577FF);
        ctx.fill(x + W - 1, y, x + W, y + H, 0xFF5577FF);
        ItemStack rs = new ItemStack(r.result, r.count);
        ctx.drawTextWithShadow(mc.textRenderer, rs.getName(), x + 8, y + 7, 0xFFFFFFFF);
        int gx = x + 10, gy = y + 24;
        for (int i = 0; i < 9; i++) {
            int cx = gx + (i % 3) * 19, cy = gy + (i / 3) * 19;
            List<Item> c = r.cells[i];
            if (r.kind == 0 || c != null) {
                ctx.fill(cx - 1, cy - 1, cx + 17, cy + 17, 0xFF373737);
                ctx.fill(cx, cy, cx + 16, cy + 16, 0xFF8B8B8B);
            }
            if (c != null && !c.isEmpty()) {
                Item item = c.get((int) ((now - p.start) / 900) % c.size());
                ctx.drawItem(new ItemStack(item), cx, cy);
            }
        }
        ctx.drawTextWithShadow(mc.textRenderer, Text.literal("→"), gx + 62, gy + 22, 0xFFFFFF55);
        int rx = gx + 82, ry = gy + 19;
        ctx.fill(rx - 1, ry - 1, rx + 17, ry + 17, 0xFF373737);
        ctx.fill(rx, ry, rx + 16, ry + 16, 0xFF8B8B8B);
        ctx.drawItem(rs, rx, ry);
        ctx.drawStackOverlay(mc.textRenderer, rs, rx, ry);
        String foot = r.label + (p.list.size() > 1 ? "   " + (ri + 1) + "/" + p.list.size() : "");
        ctx.drawTextWithShadow(mc.textRenderer, Text.literal(foot), x + 8, y + H - 14, 0xFFAAAAAA);
    }

    // ---------------------------------------------------------------- sohbet kaydı

    static boolean wordCh(char c) { return Character.isLetterOrDigit(c) || c == '_'; }

    static void maybeLog(String s) {
        if (tracked.isEmpty() || s == null) return;
        String low = s.toLowerCase(Locale.ROOT);
        int sep = -1;
        for (int i = 0; i < low.length(); i++) {
            char c = low.charAt(i);
            if (c == ':' || c == '»' || c == '>' || c == '›' || c == '→') { sep = i; break; }
        }
        if (sep < 0) return;
        for (String n : tracked) {
            int i = low.indexOf(n);
            if (i < 0 || i + n.length() > sep || sep - (i + n.length()) > 16) continue;
            if (i > 0 && wordCh(low.charAt(i - 1))) continue;
            if (i + n.length() < low.length() && wordCh(low.charAt(i + n.length()))) continue;
            try {
                Path d = dir().resolve("kayit");
                Files.createDirectories(d);
                String line = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " | " + s + "\n";
                Files.writeString(d.resolve(n + ".txt"), line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
            return;
        }
    }

    static List<String> lastLines(String player, int n) throws IOException {
        Path f = dir().resolve("kayit").resolve(clean(player).toLowerCase(Locale.ROOT) + ".txt");
        if (!Files.exists(f)) return List.of();
        List<String> all = Files.readAllLines(f, StandardCharsets.UTF_8);
        return all.subList(Math.max(0, all.size() - n), all.size());
    }

    static void oku(String player, int n) {
        try {
            List<String> l = lastLines(player, n);
            if (l.isEmpty()) { chat("§e[AI] " + player + " için kayıt yok."); return; }
            for (String s : l) chat("§7" + s);
        } catch (IOException e) {
            chat("§c[AI] Kayıt okunamadı.");
        }
    }

    static void ozet(String player) {
        try {
            List<String> l = lastLines(player, 150);
            if (l.isEmpty()) { chat("§e[AI] " + player + " için kayıt yok."); return; }
            ask(player + " adlı oyuncunun son sohbet kaydı aşağıda. Kısaca özetle: ne konuşmuş, kimlerle, dikkat çeken bir şey var mı?\n\n"
                    + String.join("\n", l), false);
        } catch (IOException e) {
            chat("§c[AI] Kayıt okunamadı.");
        }
    }
}
