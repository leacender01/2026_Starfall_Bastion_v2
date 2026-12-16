package com.starfall.bastion.client;

import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.JNI;
import org.lwjgl.system.Library;
import org.lwjgl.system.SharedLibrary;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Windows IME & full-width/half-width input guard for Chinese IME compatibility.
 */
public final class StarfallImeGuardClient {
    private static final int IME_CMODE_NATIVE = 0x0001;
    private static final int IME_CMODE_FULLSHAPE = 0x0008;
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static boolean initialized = false;
    private static boolean immLoaded = false;
    private static boolean immFailed = false;
    private static SharedLibrary imm32;
    private static long fnImmGetContext;
    private static long fnImmReleaseContext;
    private static long fnImmAssociateContext;
    private static long fnImmSetOpenStatus;
    private static long fnImmGetConversionStatus;
    private static long fnImmSetConversionStatus;

    private static long savedDefaultHimc = 0L;
    private static Boolean lastImeAllowed = null;
    private static int tickCounter = 0;

    private static final Map<Integer, Integer> SCANCODE_TO_GLFW = new HashMap<>();
    private static volatile boolean scanTableBuilt = false;
    private static Field chatInputField = null;
    private static boolean chatFieldChecked = false;

    private StarfallImeGuardClient() {}

    public static void init() {
        if (initialized) return;
        initialized = true;
        NeoForge.EVENT_BUS.addListener(StarfallImeGuardClient::onClientTickPost);
        NeoForge.EVENT_BUS.addListener(StarfallImeGuardClient::onScreenOpening);
    }

    private static void ensureScanTable() {
        if (scanTableBuilt) return;
        scanTableBuilt = true;
        try {
            int[] trackedKeys = {
                    GLFW.GLFW_KEY_SPACE, GLFW.GLFW_KEY_SLASH, GLFW.GLFW_KEY_ESCAPE, GLFW.GLFW_KEY_TAB,
                    GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_BACKSPACE, GLFW.GLFW_KEY_LEFT_SHIFT, GLFW.GLFW_KEY_RIGHT_SHIFT,
                    GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_RIGHT_CONTROL, GLFW.GLFW_KEY_LEFT_ALT, GLFW.GLFW_KEY_RIGHT_ALT,
                    GLFW.GLFW_KEY_0, GLFW.GLFW_KEY_1, GLFW.GLFW_KEY_2, GLFW.GLFW_KEY_3, GLFW.GLFW_KEY_4,
                    GLFW.GLFW_KEY_5, GLFW.GLFW_KEY_6, GLFW.GLFW_KEY_7, GLFW.GLFW_KEY_8, GLFW.GLFW_KEY_9
            };
            for (int k : trackedKeys) {
                registerScan(k);
            }
            for (int k = GLFW.GLFW_KEY_A; k <= GLFW.GLFW_KEY_Z; k++) {
                registerScan(k);
            }
            for (int k = GLFW.GLFW_KEY_F1; k <= GLFW.GLFW_KEY_F12; k++) {
                registerScan(k);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void registerScan(int glfwKey) {
        int sc = GLFW.glfwGetKeyScancode(glfwKey);
        if (sc > 0) {
            SCANCODE_TO_GLFW.putIfAbsent(sc, glfwKey);
        }
    }

    public static int recoverGlfwKey(int scancode) {
        if (scancode <= 0) return GLFW.GLFW_KEY_UNKNOWN;
        ensureScanTable();
        return SCANCODE_TO_GLFW.getOrDefault(scancode, GLFW.GLFW_KEY_UNKNOWN);
    }

    public static boolean shouldRecoverGameplayKey() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && !shouldAllowIme(mc.screen);
    }

    public static boolean shouldAllowIme(Screen screen) {
        if (screen == null) return false;
        if (screen instanceof ChatScreen) {
            return !isTypingCommandInChat((ChatScreen) screen);
        }
        if (screen instanceof AbstractSignEditScreen || screen instanceof BookEditScreen) {
            return true;
        }
        return hasFocusedEditableBox(screen);
    }

    private static boolean isTypingCommandInChat(ChatScreen chat) {
        try {
            if (!chatFieldChecked) {
                chatFieldChecked = true;
                for (Field f : ChatScreen.class.getDeclaredFields()) {
                    if (EditBox.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        chatInputField = f;
                        break;
                    }
                }
            }
            if (chatInputField != null) {
                Object obj = chatInputField.get(chat);
                if (obj instanceof EditBox box) {
                    String val = box.getValue();
                    if (val != null && (val.startsWith("/") || val.startsWith("\uFF0F"))) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean hasFocusedEditableBox(GuiEventListener listener) {
        GuiEventListener cur = listener;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            if (cur instanceof EditBox box) {
                return box.canConsumeInput();
            }
            if (cur instanceof ContainerEventHandler handler) {
                cur = handler.getFocused();
            } else {
                break;
            }
        }
        return false;
    }

    private static void onScreenOpening(ScreenEvent.Opening event) {
        syncImeForScreen(event != null ? event.getNewScreen() : null, true);
    }

    private static void onClientTickPost(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        tickCounter++;
        boolean allow = shouldAllowIme(mc.screen);
        if (lastImeAllowed == null || lastImeAllowed != allow || (tickCounter % 10 == 0 && !allow)) {
            syncImeForScreen(mc.screen, false);
        }
    }

    private static void syncImeForScreen(Screen screen, boolean force) {
        if (!IS_WINDOWS) return;
        boolean allow = shouldAllowIme(screen);
        if (!force && lastImeAllowed != null && lastImeAllowed == allow && (tickCounter % 10 != 0)) {
            return;
        }
        if (!ensureImmLoaded()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        Window window = mc.getWindow();
        if (window == null) return;
        long glfwHandle = window.getWindow();
        if (glfwHandle == 0L) return;
        try {
            long hwnd = GLFWNativeWin32.glfwGetWin32Window(glfwHandle);
            if (hwnd == 0L) return;

            long activeHimc = JNI.callPP(hwnd, fnImmGetContext);
            if (activeHimc != 0L) {
                if (savedDefaultHimc == 0L) {
                    savedDefaultHimc = activeHimc;
                }
                if (!allow) {
                    JNI.callPI(activeHimc, 0, fnImmSetOpenStatus);
                    stripFullWidthOrNative(activeHimc, true);
                    JNI.callPPI(hwnd, activeHimc, fnImmReleaseContext);
                    if (fnImmAssociateContext != 0L) {
                        JNI.callPPP(hwnd, 0L, fnImmAssociateContext);
                    }
                } else {
                    stripFullWidthOrNative(activeHimc, false);
                    JNI.callPPI(hwnd, activeHimc, fnImmReleaseContext);
                }
            } else if (allow && savedDefaultHimc != 0L && fnImmAssociateContext != 0L) {
                JNI.callPPP(hwnd, savedDefaultHimc, fnImmAssociateContext);
                long reattached = JNI.callPP(hwnd, fnImmGetContext);
                if (reattached != 0L) {
                    stripFullWidthOrNative(reattached, false);
                    JNI.callPPI(hwnd, reattached, fnImmReleaseContext);
                }
            }
            lastImeAllowed = allow;
        } catch (Throwable ignored) {
        }
    }

    private static void stripFullWidthOrNative(long himc, boolean stripNative) {
        if (himc == 0L || fnImmGetConversionStatus == 0L || fnImmSetConversionStatus == 0L) return;
        int[] conv = new int[1];
        int[] sent = new int[1];
        int ok = JNI.callPPPI(himc, conv, sent, fnImmGetConversionStatus);
        if (ok == 0) return;
        int targetConv = conv[0] & ~IME_CMODE_FULLSHAPE;
        if (stripNative) {
            targetConv &= ~IME_CMODE_NATIVE;
        }
        if (targetConv != conv[0]) {
            JNI.callPI(himc, targetConv, sent[0], fnImmSetConversionStatus);
        }
    }

    private static boolean ensureImmLoaded() {
        if (immLoaded) return !immFailed;
        immLoaded = true;
        try {
            imm32 = Library.loadNative(StarfallImeGuardClient.class, "org.lwjgl", "imm32");
            fnImmGetContext = imm32.getFunctionAddress("ImmGetContext");
            fnImmReleaseContext = imm32.getFunctionAddress("ImmReleaseContext");
            fnImmAssociateContext = imm32.getFunctionAddress("ImmAssociateContext");
            fnImmSetOpenStatus = imm32.getFunctionAddress("ImmSetOpenStatus");
            fnImmGetConversionStatus = imm32.getFunctionAddress("ImmGetConversionStatus");
            fnImmSetConversionStatus = imm32.getFunctionAddress("ImmSetConversionStatus");
            if (fnImmGetContext == 0L || fnImmReleaseContext == 0L || fnImmSetOpenStatus == 0L) {
                immFailed = true;
            }
        } catch (Throwable t) {
            immFailed = true;
        }
        return !immFailed;
    }
}
