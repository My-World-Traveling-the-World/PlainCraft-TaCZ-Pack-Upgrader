package local.plaincraft.taczupgrader;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

final class PackUpgrader {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String UPGRADE_MARKER = ".plaincraft-tacz-1.21.1-upgraded.json";

    private PackUpgrader() {}

    static void run(Path folder, Logger logger) {
        if (!Files.isDirectory(folder)) return;
        List<Path> packs = new ArrayList<>();
        try (var stream = Files.list(folder)) {
            stream.filter(Files::isRegularFile).filter(PackUpgrader::archive).forEach(packs::add);
        } catch (IOException error) {
            logger.error("Could not scan TACZ packs", error);
            return;
        }
        removeMissingCustomRecipeIngredients(packs, folder.resolveSibling("tacz-resource-repair-backups"), logger);
        for (Path pack : packs) {
            try {
                if (!needsUpgrade(pack)) continue;
                Path backup = folder.resolveSibling("tacz+1.20.1");
                Files.createDirectories(backup);
                Path saved = unique(backup.resolve(pack.getFileName()));
                Path target = upgradedName(pack);
                logger.info("Upgrading TACZ pack {} and backing up original to {}", pack.getFileName(), saved.getFileName());
                Files.move(pack, saved, StandardCopyOption.ATOMIC_MOVE);
                try {
                    upgrade(saved, target);
                } catch (Throwable failure) {
                    Files.move(saved, pack, StandardCopyOption.REPLACE_EXISTING);
                    throw failure;
                }
            } catch (Throwable error) {
                logger.error("TACZ pack upgrade failed for {}; original remains available.", pack.getFileName(), error);
            }
        }
        sanitizeConvertedPacks(folder, logger);
        applyManualWemqlWPrices(folder, logger);
    }

    private static boolean needsUpgrade(Path pack) throws IOException {
        try (ZipFile zip = new ZipFile(pack.toFile())) {
            if (zip.getEntry(UPGRADE_MARKER) != null) return false;
            boolean hasMeta = zip.stream().anyMatch(e -> e.getName().endsWith("gunpack.meta.json"));
            if (!hasMeta) return false;
            return zip.stream().filter(e -> !e.isDirectory() && e.getName().endsWith(".json")).anyMatch(e -> {
                try { return containsLegacyData(JsonParser.parseString(read(zip.getInputStream(e)))); }
                catch (IOException ignored) { return false; }
                catch (RuntimeException ignored) { return false; }
            });
        }
    }

    /**
     * Removes only TaCZ custom-item materials that point at an ID absent from
     * every loaded gun pack. Vanilla items and tags are deliberately left
     * alone because they must be resolved against the live game registry.
     */
    private static void removeMissingCustomRecipeIngredients(
            List<Path> packs,
            Path backups,
            Logger logger) {
        Set<String> knownCustomIds = new HashSet<>();
        for (Path pack : packs) {
            try (ZipFile zip = new ZipFile(pack.toFile())) {
                zip.stream()
                        .filter(entry -> entry.getName()
                                .matches("^data/[^/]+/index/(guns|attachments|ammo)/.+\\.json$"))
                        .forEach(entry -> {
                            String[] parts = entry.getName().split("/");
                            knownCustomIds.add(parts[1] + ":" + fileStem(entry.getName()));
                        });
            } catch (IOException failure) {
                logger.warn("TaCZ recipe audit could not read {}.", pack.getFileName(), failure);
            }
        }
        if (knownCustomIds.isEmpty()) return;
        for (Path pack : packs) {
            try {
                removeMissingCustomRecipeIngredients(pack, backups, knownCustomIds, logger);
            } catch (Throwable failure) {
                logger.warn("TaCZ recipe audit could not sanitize {}.", pack.getFileName(), failure);
            }
        }
    }

    private static void removeMissingCustomRecipeIngredients(
            Path pack,
            Path backups,
            Set<String> knownCustomIds,
            Logger logger) throws IOException {
        Map<String, JsonObject> replacements = new java.util.HashMap<>();
        int removed = 0;
        try (ZipFile zip = new ZipFile(pack.toFile())) {
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().matches("^data/[^/]+/recipe/.+\\.json$")) continue;
                JsonObject recipe;
                try {
                    recipe = JsonParser.parseString(read(zip.getInputStream(entry))).getAsJsonObject();
                } catch (Throwable ignored) {
                    continue;
                }
                if (!"tacz:gun_smith_table_crafting".equals(string(recipe, "type"))) continue;
                JsonArray materials = array(recipe, "materials");
                if (materials == null || materials.size() == 0) continue;
                JsonArray retained = new JsonArray();
                boolean changed = false;
                for (JsonElement material : materials) {
                    if (!material.isJsonObject()) {
                        retained.add(material);
                        continue;
                    }
                    JsonObject materialObject = material.getAsJsonObject();
                    String customId = customIngredientId(object(materialObject, "item"));
                    if (customId != null && !knownCustomIds.contains(customId)) {
                        changed = true;
                        removed++;
                        continue;
                    }
                    retained.add(materialObject);
                }
                if (changed) {
                    recipe.add("materials", retained);
                    replacements.put(entry.getName(), recipe);
                }
            }
        }
        if (replacements.isEmpty()) return;
        Files.createDirectories(backups);
        Path backup = backups.resolve(pack.getFileName());
        if (!Files.exists(backup)) Files.copy(pack, backup);
        Path writing = pack.resolveSibling(pack.getFileName() + ".recipe-repairing");
        Files.deleteIfExists(writing);
        try (ZipFile source = new ZipFile(pack.toFile());
             ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(writing))) {
            var entries = source.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                output.putNextEntry(new ZipEntry(entry.getName()));
                JsonObject replacement = replacements.get(entry.getName());
                if (replacement != null) {
                    output.write(GSON.toJson(replacement).getBytes(StandardCharsets.UTF_8));
                } else {
                    try (InputStream input = source.getInputStream(entry)) {
                        input.transferTo(output);
                    }
                }
                output.closeEntry();
            }
        }
        Files.move(writing, pack, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        logger.warn("TaCZ recipe audit removed {} missing custom ingredient{} from {}.",
                removed, removed == 1 ? "" : "s", pack.getFileName());
    }

    private static String customIngredientId(JsonObject item) {
        if (item == null || !"tacz:nbt".equals(string(item, "type"))) return null;
        JsonObject nbt = object(item, "nbt");
        if (nbt == null) return null;
        for (String key : List.of("AmmoId", "AttachmentId", "GunId")) {
            String id = string(nbt, key);
            if (!id.isBlank()) return id;
        }
        return null;
    }

    private static void upgrade(Path source, Path target) throws IOException {
        Path writing = target.resolveSibling(target.getFileName() + ".writing");
        Files.deleteIfExists(writing);
        try (ZipFile input = new ZipFile(source.toFile()); ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(writing))) {
            var entries = input.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace("/recipes/", "/recipe/");
                output.putNextEntry(new ZipEntry(name));
                try (InputStream stream = input.getInputStream(entry)) {
                    if (name.endsWith(".json")) output.write(convert(name, read(stream)).getBytes(StandardCharsets.UTF_8));
                    else stream.transferTo(output);
                }
                output.closeEntry();
            }
            output.putNextEntry(new ZipEntry(UPGRADE_MARKER));
            output.write("{\"schema\":1,\"upgradedFor\":\"tacz-1.21.1\"}".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        Files.move(writing, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String convert(String path, String text) {
        JsonElement root;
        try { root = JsonParser.parseString(text); } catch (RuntimeException ignored) { return text; }
        if (!root.isJsonObject()) return text;
        JsonObject json = root.getAsJsonObject();
        if (path.contains("/data/blocks/")) blockData(json);
        if (path.contains("/tacz_loot_injectors/")) loot(json);
        if (path.contains("/recipe/")) recipe(json);
        return GSON.toJson(root);
    }

    private static void blockData(JsonObject json) {
        JsonArray tabs = array(json, "tabs"); if (tabs == null) return;
        for (JsonElement tab : tabs) if (tab.isJsonObject()) stack(object(tab.getAsJsonObject(), "icon"));
    }

    private static void loot(JsonObject json) {
        JsonArray pools = array(json, "pools"); if (pools == null) return;
        for (JsonElement pool : pools) for (JsonElement entry : list(pool, "entries")) for (JsonElement function : list(entry, "functions")) {
            if (!function.isJsonObject()) continue;
            JsonObject value = function.getAsJsonObject();
            if (!"minecraft:set_nbt".equals(string(value, "function"))) continue;
            JsonElement tag = value.remove("tag"); if (tag == null) continue;
            value.addProperty("function", "minecraft:set_components");
            JsonObject components = new JsonObject(); components.add("minecraft:custom_data", tag); value.add("components", components);
        }
    }

    private static void recipe(JsonObject json) {
        String type = string(json, "type");
        if ("tacz:gun_smith_table_crafting".equals(type)) {
            for (JsonElement material : list(json, "materials")) if (material.isJsonObject()) ingredient(object(material.getAsJsonObject(), "item"), false);
            JsonObject result = object(json, "result"); if (result != null && "custom".equals(string(result, "type"))) stack(object(result, "item"));
        } else if ("minecraft:crafting_shaped".equals(type)) {
            JsonObject key = object(json, "key"); if (key != null) for (Map.Entry<String, JsonElement> value : key.entrySet()) if (value.getValue().isJsonObject()) ingredient(value.getValue().getAsJsonObject(), true);
            stack(object(json, "result"));
        } else if ("minecraft:crafting_shapeless".equals(type)) {
            for (JsonElement value : list(json, "ingredients")) if (value.isJsonObject()) ingredient(value.getAsJsonObject(), true);
            stack(object(json, "result"));
        }
    }

    private static void ingredient(JsonObject json, boolean vanillaRecipe) {
        if (json == null) return;
        String type = string(json, "type");
        if ("forge:nbt".equals(type) || "forge:partial_nbt".equals(type)) {
            JsonElement item = json.remove("item");
            JsonElement nbt = json.remove("nbt");
            if (vanillaRecipe) {
                // 普通合成表（shaped/shapeless）不支持自定义 NBT 组件，丢弃 NBT 并退化为按 item 匹配。
                json.remove("type");
                if (item != null) json.add("item", item);
            } else {
                // TaCZ 枪械台材料：必须保留 NBT，否则弹药/枪械配方会因缺少 AmmoId 等而无法匹配。
                json.addProperty("type", "tacz:nbt");
                json.addProperty("partial", "forge:partial_nbt".equals(type));
                if (item != null) json.add("items", item);
                if (nbt != null) json.add("nbt", nbt);
            }
        }
        JsonElement tag = json.get("tag");
        if (tag != null && tag.isJsonPrimitive()) {
            json.addProperty("tag", migrateTag(tag.getAsString()));
        }
    }

    /**
     * 将 Forge 标签与过时的旧单数标签映射到 Fabric 约定标签的当前名称。
     * 仅做已知映射，未知标签原样保留，交由游戏运行时解析。
     */
    private static String migrateTag(String tag) {
        String migrated = tag.replace("forge:", "c:");
        return switch (migrated) {
            case "c:leather" -> "c:leathers";
            case "c:glass" -> "c:glass_blocks";
            case "c:gunpowder" -> "c:gunpowders";
            case "c:ingots" -> "c:ingots/iron"; // 保守：历史上少数包用裸 ingots 表铁锭
            case "c:gems" -> "c:gems/diamond";   // 同上，兜底
            default -> migrated;
        };
    }

    private static void stack(JsonObject json) {
        if (json == null) return;
        JsonElement item = json.remove("item"); if (item != null) json.add("id", item);
        JsonElement nbt = json.remove("nbt"); if (nbt == null) return;
        JsonObject components = object(json, "components"); if (components == null) { components = new JsonObject(); json.add("components", components); }
        components.add("minecraft:custom_data", nbt);
    }

    private static boolean containsLegacyData(JsonElement value) {
        if (value == null || value.isJsonNull()) return false;
        if (value.isJsonArray()) {
            for (JsonElement child : value.getAsJsonArray()) {
                if (containsLegacyData(child)) return true;
            }
            return false;
        }
        if (!value.isJsonObject()) return false;
        JsonObject object = value.getAsJsonObject();
        String type = string(object, "type");
        String function = string(object, "function");
        if ("forge:nbt".equals(type)
                || "forge:partial_nbt".equals(type)
                || "minecraft:set_nbt".equals(function)) {
            return true;
        }
        if (object.has("item") && object.has("nbt")) {
            return true;
        }
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            if (containsLegacyData(entry.getValue())) return true;
        }
        return false;
    }

    /**
     * Drops gun, attachment, ammo, and block entries whose author package
     * omitted the display asset they reference. Entries are unavailable in
     * creative tabs and their matching recipes are removed from normal play.
     */
    private static void sanitizeConvertedPacks(Path folder, Logger logger) {
        List<Path> packs = new ArrayList<>();
        Set<String> availableAssets = new HashSet<>();
        try (var files = Files.list(folder)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".zip"))
                    .forEach(packs::add);
        } catch (IOException failure) {
            logger.warn("TaCZ resource audit could not scan {}.", folder, failure);
            return;
        }
        for (Path pack : packs) {
            try (ZipFile zip = new ZipFile(pack.toFile())) {
                zip.stream().filter(entry -> !entry.isDirectory())
                        .map(ZipEntry::getName).forEach(availableAssets::add);
            } catch (IOException failure) {
                logger.warn("TaCZ resource audit could not read {}.", pack.getFileName(), failure);
            }
        }
        for (Path pack : packs) {
            try {
                sanitizeBrokenIndexes(pack, folder.resolveSibling("tacz-resource-repair-backups"),
                        availableAssets, logger);
            } catch (Throwable failure) {
                logger.warn("TaCZ resource audit could not inspect {}.", pack.getFileName(), failure);
            }
        }
    }

    private static void sanitizeBrokenIndexes(
            Path pack,
            Path backups,
            Set<String> availableAssets,
            Logger logger) throws IOException {
        Set<String> invalid = new HashSet<>();
        Set<String> invalidIds = new HashSet<>();
        try (ZipFile zip = new ZipFile(pack.toFile())) {
            zip.stream()
                    .filter(entry -> entry.getName().matches("^data/[^/]+/index/(guns|attachments|ammo|blocks)/.+\\.json$"))
                    .forEach(entry -> {
                        try {
                            String[] parts = entry.getName().split("/");
                            String namespace = parts[1];
                            String group = parts[3];
                            JsonObject index = JsonParser.parseString(read(zip.getInputStream(entry))).getAsJsonObject();
                            String displayFile = resourceFile(displayRoot(group), string(index, "display"), ".json");
                            if (displayFile == null || !availableAssets.contains(displayFile)) {
                                invalid.add(entry.getName());
                                invalidIds.add(namespace + ":" + fileStem(entry.getName()));
                                return;
                            }
                            JsonObject display = JsonParser.parseString(read(zip.getInputStream(zip.getEntry(displayFile)))).getAsJsonObject();
                            String modelFile = resourceFile("geo_models", string(display, "model"), ".json");
                            String textureFile = resourceFile("textures", string(display, "texture"), ".png");
                            String slotFile = resourceFile("textures", string(display, "slot"), ".png");
                            if ((modelFile != null && !availableAssets.contains(modelFile))
                                    || (textureFile != null && !availableAssets.contains(textureFile))
                                    || (slotFile != null && !availableAssets.contains(slotFile))) {
                                invalid.add(entry.getName());
                                invalidIds.add(namespace + ":" + fileStem(entry.getName()));
                            }
                        } catch (Throwable ignored) {
                            invalid.add(entry.getName());
                        }
                    });
        }
        if (invalid.isEmpty()) return;

        Files.createDirectories(backups);
        Path backup = backups.resolve(pack.getFileName());
        if (!Files.exists(backup)) Files.copy(pack, backup);
        Path writing = pack.resolveSibling(pack.getFileName() + ".resource-repairing");
        Files.deleteIfExists(writing);
        try (ZipFile source = new ZipFile(pack.toFile());
             ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(writing))) {
            var entries = source.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || invalid.contains(entry.getName())) continue;
                if (entry.getName().matches("^data/[^/]+/recipe/.+\\.json$")) {
                    String recipe = read(source.getInputStream(entry));
                    boolean referencesInvalid = invalidIds.stream().anyMatch(recipe::contains);
                    if (referencesInvalid) continue;
                }
                output.putNextEntry(new ZipEntry(entry.getName()));
                try (InputStream input = source.getInputStream(entry)) {
                    input.transferTo(output);
                }
                output.closeEntry();
            }
        }
        Files.move(writing, pack, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        logger.warn("TaCZ resource audit hid {} incomplete entr{} from {}.",
                invalid.size(), invalid.size() == 1 ? "y" : "ies", pack.getFileName());
    }

    private static String displayRoot(String group) {
        return switch (group) {
            case "guns" -> "display/guns";
            case "attachments" -> "display/attachments";
            case "ammo" -> "display/ammo";
            case "blocks" -> "display/blocks";
            default -> "";
        };
    }

    private static String fileStem(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        return path.substring(slash + 1, dot);
    }

    private static String resourceFile(String root, String identifier, String extension) {
        int split = identifier == null ? -1 : identifier.indexOf(':');
        if (split <= 0 || split == identifier.length() - 1) return null;
        return "assets/" + identifier.substring(0, split) + "/" + root + "/"
                + identifier.substring(split + 1) + extension;
    }

    /**
     * Manual economy table for the Wemql W package. This is deliberately
     * explicit: the converter never infers prices for unrelated packages.
     */
    private static void applyManualWemqlWPrices(Path folder, Logger logger) {
        Path pack = folder.resolve("wemql_w_0.0.8+1.21.1.zip");
        if (!Files.isRegularFile(pack)) return;
        Map<String, Integer> prices = new LinkedHashMap<>();
        prices.put("data/wemql_w/recipe/gun/ash12.json", 20);
        prices.put("data/wemql_w/recipe/gun/asval.json", 30);
        prices.put("data/wemql_w/recipe/gun/awm.json", 40);
        prices.put("data/wemql_w/recipe/gun/m14.json", 30);
        prices.put("data/wemql_w/recipe/gun/m250.json", 30);
        prices.put("data/wemql_w/recipe/gun/m7_l_1.json", 30);
        prices.put("data/wemql_w/recipe/gun/m82.json", 40);
        prices.put("data/wemql_w/recipe/gun/sr25.json", 40);
        prices.put("data/wemql_w/recipe/attachments/grip_rygz.json", 10);
        prices.put("data/wemql_w/recipe/attachments/muzzle_m7.json", 10);
        prices.put("data/wemql_w/recipe/attachments/scope_m7.json", 10);
        prices.put("data/wemql_w/recipe/attachments/sight_zuhe.json", 5);
        try {
            Path backupDir = folder.resolveSibling("tacz-manual-economy-backups");
            Files.createDirectories(backupDir);
            Path backup = backupDir.resolve(pack.getFileName());
            if (!Files.exists(backup)) Files.copy(pack, backup);
            Path writing = pack.resolveSibling(pack.getFileName() + ".economy-repairing");
            Files.deleteIfExists(writing);
            try (ZipFile source = new ZipFile(pack.toFile());
                 ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(writing))) {
                var entries = source.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    output.putNextEntry(new ZipEntry(entry.getName()));
                    Integer price = prices.get(entry.getName());
                    if (price != null) {
                        JsonObject recipe = JsonParser.parseString(read(source.getInputStream(entry))).getAsJsonObject();
                        JsonArray materials = new JsonArray();
                        JsonObject item = new JsonObject();
                        item.addProperty("type", "tacz:nbt");
                        JsonObject nbt = new JsonObject();
                        nbt.addProperty("AmmoId", "wemql_w:hfb");
                        item.add("nbt", nbt);
                        item.addProperty("partial", true);
                        item.addProperty("items", "tacz:ammo");
                        JsonObject material = new JsonObject();
                        material.add("item", item);
                        material.addProperty("count", price);
                        materials.add(material);
                        recipe.add("materials", materials);
                        output.write(GSON.toJson(recipe).getBytes(StandardCharsets.UTF_8));
                    } else {
                        try (InputStream input = source.getInputStream(entry)) {
                            input.transferTo(output);
                        }
                    }
                    output.closeEntry();
                }
            }
            Files.move(writing, pack, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            logger.info("Applied manual Wemql W economy: {} gun/attachment recipes use wemql_w:hfb.", prices.size());
        } catch (Throwable failure) {
            logger.warn("Could not apply manual Wemql W economy table.", failure);
        }
    }

    private static JsonObject object(JsonObject json, String key) { JsonElement e = json == null ? null : json.get(key); return e != null && e.isJsonObject() ? e.getAsJsonObject() : null; }
    private static JsonArray array(JsonObject json, String key) { JsonElement e = json == null ? null : json.get(key); return e != null && e.isJsonArray() ? e.getAsJsonArray() : null; }
    private static List<JsonElement> list(JsonElement parent, String key) { return parent != null && parent.isJsonObject() && array(parent.getAsJsonObject(), key) != null ? array(parent.getAsJsonObject(), key).asList() : List.of(); }
    private static String string(JsonObject json, String key) { JsonElement e = json == null ? null : json.get(key); return e != null && e.isJsonPrimitive() ? e.getAsString() : ""; }
    private static String read(InputStream input) throws IOException { ByteArrayOutputStream out = new ByteArrayOutputStream(); input.transferTo(out); return out.toString(StandardCharsets.UTF_8); }
    private static boolean archive(Path path) { String n = path.getFileName().toString().toLowerCase(Locale.ROOT); return n.endsWith(".zip") || n.endsWith(".jar"); }
    private static Path upgradedName(Path pack) { String n = pack.getFileName().toString(); int dot = n.lastIndexOf('.'); String base = dot < 0 ? n : n.substring(0, dot); return base.endsWith("+1.21.1") ? pack : pack.resolveSibling(base + "+1.21.1.zip"); }
    private static Path unique(Path desired) { if (!Files.exists(desired)) return desired; String n = desired.getFileName().toString(); int dot = n.lastIndexOf('.'); String b = dot < 0 ? n : n.substring(0, dot); String x = dot < 0 ? "" : n.substring(dot); for (int i = 2;; i++) { Path p = desired.resolveSibling(b + "-" + i + x); if (!Files.exists(p)) return p; } }
}
