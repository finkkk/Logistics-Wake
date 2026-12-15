package io.github.finkkk.logisticswake;

import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.List;

/** 服务端配置的定义和命名访问。时长以秒配置，需要 tick 数时在这里换算。 */
final class WakeSettings {
    record Entry(String key, int min, int max, ModConfigSpec.IntValue value) {
        int get() { return value.get(); }
    }

    private final Entry cooldown, hold, limit, chunkLimit, idle;
    private final ModConfigSpec spec;

    private WakeSettings(Entry cooldown, Entry hold, Entry limit, Entry chunkLimit, Entry idle,
                         ModConfigSpec spec) {
        this.cooldown = cooldown;
        this.hold = hold;
        this.limit = limit;
        this.chunkLimit = chunkLimit;
        this.idle = idle;
        this.spec = spec;
    }

    static WakeSettings create() {
        var builder = new ModConfigSpec.Builder();
        var cooldown = define(builder, "cooldownSeconds", 60, 0, 86400);
        var hold = define(builder, "maxHoldSeconds", 300, 1, 86400);
        var limit = define(builder, "maxWarehouses", 3, 1, 1024);
        var chunkLimit = define(builder, "maxWakeChunks", 16, 1, 1024);
        var idle = define(builder, "idleReleaseSeconds", 30, 1, 86400);
        return new WakeSettings(cooldown, hold, limit, chunkLimit, idle, builder.build());
    }

    private static Entry define(ModConfigSpec.Builder builder, String key, int initial, int min, int max) {
        return new Entry(key, min, max, builder.defineInRange(key, initial, min, max));
    }

    ModConfigSpec spec() { return spec; }
    List<Entry> entries() { return List.of(cooldown, hold, limit, chunkLimit, idle); }
    int cooldownSeconds() { return cooldown.get(); }
    int holdSeconds() { return hold.get(); }
    int limit() { return limit.get(); }
    int chunkLimit() { return chunkLimit.get(); }
    int idleSeconds() { return idle.get(); }
    long cooldownTicks() { return cooldownSeconds() * 20L; }
    long holdTicks() { return holdSeconds() * 20L; }
    long idleTicks() { return idleSeconds() * 20L; }
}
