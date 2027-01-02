package com.example.modname.compat;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.util.Util;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

/**
 * Small compatibility shims for Minecraft 26.2 / 26.3 API differences.
 *
 * <p>26.3 switched input from GLFW to SDL (changing key codes and the
 * {@code InputConstants.Type} constant name) and moved URI opening from
 * {@code Util.OS.openUri} to {@code Blaze3D.openUri}. These helpers resolve
 * the right API at runtime so one jar works on both versions.
 */
public final class VersionCompat {
	private static final Map<String, Integer> KEY_CACHE = new HashMap<>();
	private static final InputConstants.Type KEYBOARD_TYPE = resolveKeyboardType();

	private VersionCompat() {
	}

	private static InputConstants.Type resolveKeyboardType() {
		try {
			return InputConstants.Type.valueOf("KEYBOARD");
		} catch (IllegalArgumentException e) {
			return InputConstants.Type.valueOf("KEYSYM");
		}
	}

	public static InputConstants.Type keyboardType() {
		return KEYBOARD_TYPE;
	}

	/** Looks up a key code constant such as {@code KEY_M} from the running game. */
	public static int key(String constantName) {
		synchronized (KEY_CACHE) {
			Integer cached = KEY_CACHE.get(constantName);
			if (cached != null) {
				return cached;
			}
			int value;
			try {
				Field field = InputConstants.class.getField(constantName);
				value = field.getInt(null);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException("Missing key constant " + constantName, e);
			}
			KEY_CACHE.put(constantName, value);
			return value;
		}
	}

	public static boolean isKey(KeyEvent event, String constantName) {
		return event != null && event.key() == key(constantName);
	}

	public static boolean isEnter(KeyEvent event) {
		if (event == null) {
			return false;
		}
		int key = event.key();
		return key == key("KEY_RETURN") || key == key("KEY_NUMPADENTER");
	}

	public static void openUri(URI uri) throws Exception {
		// 26.3+ moved URI opening to Blaze3D.openUri; 26.2 uses Util.OS.openUri.
		try {
			Class<?> blaze = Class.forName("com.mojang.blaze3d.Blaze3D");
			try {
				Method method = blaze.getMethod("openUri", URI.class);
				invoke(method, null, uri);
				return;
			} catch (NoSuchMethodException ignored) {
			}
		} catch (ClassNotFoundException ignored) {
		}
		Object platform = Util.getPlatform();
		Method method = platform.getClass().getMethod("openUri", URI.class);
		invoke(method, platform, uri);
	}

	private static void invoke(Method method, Object target, Object... args) throws Exception {
		try {
			method.invoke(target, args);
		} catch (InvocationTargetException e) {
			Throwable cause = e.getCause();
			if (cause instanceof Exception exception) {
				throw exception;
			}
			if (cause instanceof Error error) {
				throw error;
			}
			throw new RuntimeException(cause);
		}
	}
}
