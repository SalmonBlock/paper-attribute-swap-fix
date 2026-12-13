package com.salmonblock.pasf;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class PASF extends JavaPlugin {

    // Paper's field behind the update-equipment-on-player-actions option. We match
    // on the exact name so we can't end up writing to some unrelated boolean that
    // happens to have "equipment" in it; the fuzzy search further down is only a
    // safety net for when Paper renames things.
    private static final String EQUIPMENT_FIELD = "updateEquipmentOnPlayerActions";

    private boolean toggled;
    private SwapListener listener;

    private Field equipmentUpdateField;
    private Object equipmentUpdateHolder;
    private boolean originalConfigValue = true;
    private boolean configFound = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        toggled = getConfig().getBoolean("enabled", true);

        configFound = findPaperConfig();
        applyState();

        listener = new SwapListener(this);
        getServer().getPluginManager().registerEvents(listener, this);

        getLogger().info("PASF " + (configFound ? "(Paper config found)" : "(fallback mode)")
                + " - vanilla swap is " + (toggled ? "ON" : "OFF"));
    }

    @Override
    public void onDisable() {
        // Drop anything we've put on players before the server stops caring about us.
        // Matters on a plugin reload, where the entities stick around and would keep
        // our transient modifiers forever.
        if (listener != null) {
            listener.reset();
        }

        if (configFound) {
            setPaperEquipmentUpdate(originalConfigValue);
            getLogger().info("Put Paper's equipment update setting back to " + originalConfigValue);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("pasf")) return false;

        toggled = !toggled;
        applyState();

        if (!toggled && listener != null) {
            listener.reset();
        }

        getConfig().set("enabled", toggled);
        saveConfig();
        sender.sendMessage("§6[PASF] §fVanilla attribute swap: "
                + (toggled ? "§aON" : "§cOFF"));
        return true;
    }

    public boolean isToggled() {
        return toggled;
    }

    public boolean isConfigFound() {
        return configFound;
    }

    private void applyState() {
        if (!configFound) return;

        // Switching on means turning Paper's equipment update off, which is what
        // lets vanilla's attribute mixing through. Switching off hands the setting
        // back to whatever the server owner had, rather than assuming they wanted
        // it true - plenty of people set it false themselves.
        setPaperEquipmentUpdate(toggled ? false : originalConfigValue);
    }

    private boolean findPaperConfig() {
        try {
            Class<?> gc = Class.forName("io.papermc.paper.configuration.GlobalConfiguration");
            Object config = gc.getMethod("get").invoke(null);

            List<ConfigField> maybes = new ArrayList<>();

            for (Field section : gc.getDeclaredFields()) {
                if (Modifier.isStatic(section.getModifiers())) continue;

                section.setAccessible(true);
                Object sectionObj = section.get(config);
                if (sectionObj == null) continue;

                for (Field f : sectionObj.getClass().getDeclaredFields()) {
                    if (f.getType() != boolean.class) continue;

                    if (f.getName().equals(EQUIPMENT_FIELD)) {
                        bind(new ConfigField(section.getName(), sectionObj, f));
                        return true;
                    }
                    if (f.getName().toLowerCase(Locale.ROOT).contains("equipment")) {
                        maybes.add(new ConfigField(section.getName(), sectionObj, f));
                    }
                }
            }

            if (maybes.size() == 1) {
                ConfigField only = maybes.get(0);
                getLogger().warning("Paper no longer has a field called " + EQUIPMENT_FIELD
                        + ", falling back to " + only.describe() + ". Worth double checking that's"
                        + " still the right setting before trusting this build.");
                bind(only);
                return true;
            }

            if (maybes.size() > 1) {
                // Guessing here would give someone a bug that looks like a PASF fault
                // but is really us writing to the wrong option. Better to bail out.
                getLogger().warning("Found several equipment booleans in Paper's config and none"
                        + " named " + EQUIPMENT_FIELD + ", so not guessing. Using fallback mode.");
                for (ConfigField maybe : maybes) {
                    getLogger().warning("  candidate: " + maybe.describe());
                }
                return false;
            }

            getLogger().warning("Paper's config is there but has no equipment setting in it."
                    + " Using fallback mode.");
        } catch (ClassNotFoundException e) {
            getLogger().warning("Not running on Paper, so there's no config to flip. Fallback mode.");
        } catch (Exception e) {
            getLogger().warning("Couldn't read Paper's config: " + e.getMessage());
        }
        return false;
    }

    private void bind(ConfigField target) throws IllegalAccessException {
        target.field().setAccessible(true);
        equipmentUpdateField = target.field();
        equipmentUpdateHolder = target.holder();
        originalConfigValue = target.field().getBoolean(target.holder());
        getLogger().info("Using " + target.describe() + ", currently " + originalConfigValue);
    }

    private void setPaperEquipmentUpdate(boolean value) {
        if (equipmentUpdateField == null) return;
        try {
            equipmentUpdateField.setBoolean(equipmentUpdateHolder, value);
        } catch (Exception e) {
            // If we can't write it once we won't be able to write it later either.
            // Give up on the config route so the listener switches to its fallback.
            getLogger().warning("Couldn't write Paper's equipment setting: " + e.getMessage());
            configFound = false;
        }
    }

    private record ConfigField(String section, Object holder, Field field) {
        String describe() {
            return section + "." + field.getName();
        }
    }
}
