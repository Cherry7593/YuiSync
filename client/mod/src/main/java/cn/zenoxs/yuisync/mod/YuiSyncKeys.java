package cn.zenoxs.yuisync.mod;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.resources.Identifier;

//? if >=26.1 {
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
//?} else {
/*import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
*///?}

/** 快捷键：默认 K 打开 YuiSync（原版按键设置「YuiSync」分类下可改）。 */
public final class YuiSyncKeys {
    private static KeyMapping open;

    private YuiSyncKeys() {
    }

    static void register() {
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("yuisync", "main"));
        KeyMapping k = new KeyMapping("key.yuisync.open", InputConstants.KEY_K, category);
        //? if >=26.1 {
        open = KeyMappingHelper.registerKeyMapping(k);
        //?} else {
        /*open = KeyBindingHelper.registerKeyBinding(k);
        *///?}
    }

    /** 游戏内（无界面时）按下打开键。 */
    static boolean consumeOpen() {
        boolean any = false;
        while (open != null && open.consumeClick()) any = true;
        return any;
    }

    /** 界面内再次按下打开键即关闭（不在输入框里时）。 */
    public static boolean matchesOpen(KeyEvent e) {
        return open != null && open.matches(e);
    }
}
