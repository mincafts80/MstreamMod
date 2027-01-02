package com.example.modname;

import com.example.modname.compat.VersionCompat;
import com.example.modname.config.MStreamConfig;
import com.example.modname.gui.MusicHud;
import com.example.modname.gui.MusicScreen;
import com.example.modname.gui.NowPlayingScreen;
import com.example.modname.listenbrainz.ListenBrainzScrobbler;
import com.example.modname.music.MusicPlayer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ModMain implements ClientModInitializer {
	public static final String MOD_ID = "mstreammusic";
	private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static KeyMapping keyBinding;
	private static KeyMapping playPauseBinding;
	private static KeyMapping nowPlayingBinding;

	@Override
	public void onInitializeClient() {
		MStreamConfig startupConfig = MStreamConfig.load();
		MusicPlayer.setVolume(startupConfig.volume);
		MusicPlayer.setRepeat(startupConfig.repeat);
		ListenBrainzScrobbler.configure(startupConfig);

		KeyMapping.Category category = KeyMapping.Category.register(
				Identifier.fromNamespaceAndPath(MOD_ID, "music")
		);

		// Key binding to open the music GUI (M key)
		keyBinding = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.mstreammusic.open",
				VersionCompat.keyboardType(),
				VersionCompat.key("KEY_M"),
				category
		));

		// Key binding to pause/resume/restart music without opening the GUI (P key)
		playPauseBinding = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.mstreammusic.play_pause",
				VersionCompat.keyboardType(),
				VersionCompat.key("KEY_P"),
				category
		));

		// Key binding to open the Now Playing menu (art, progress, repeat) (N key)
		nowPlayingBinding = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.mstreammusic.now_playing",
				VersionCompat.keyboardType(),
				VersionCompat.key("KEY_N"),
				category
		));

		HudElementRegistry.addLast(
				Identifier.fromNamespaceAndPath(MOD_ID, "now_playing"),
				new MusicHud()
		);

		// Register tick event to handle playback and key presses
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			MusicPlayer.tick();
			ListenBrainzScrobbler.tick();

			while (playPauseBinding.consumeClick()) {
				// Only trigger during gameplay, not while typing in a screen/chat field.
				if (client.gui.screen() == null) {
					boolean handled = MusicPlayer.togglePlayPauseOrResume();
					if (!handled) {
						client.setScreenAndShow(new MusicScreen());
					}
				}
			}

			while (keyBinding.consumeClick()) {
				// Don't stack multiple music screens on top of each other
				if (client.gui.screen() == null) {
					client.setScreenAndShow(new MusicScreen());
				}
			}

			while (nowPlayingBinding.consumeClick()) {
				if (client.gui.screen() == null) {
					client.setScreenAndShow(new NowPlayingScreen());
				}
			}
		});

		LOGGER.info("MStream Music initialized (M = menu, P = play/pause, N = now playing, HUD enabled)");
	}

	public static String openMenuKeyLabel() {
		return keyBinding == null ? "M" : keyBinding.getTranslatedKeyMessage().getString();
	}

	public static String playPauseKeyLabel() {
		return playPauseBinding == null ? "P" : playPauseBinding.getTranslatedKeyMessage().getString();
	}

	public static String nowPlayingKeyLabel() {
		return nowPlayingBinding == null ? "N" : nowPlayingBinding.getTranslatedKeyMessage().getString();
	}
}
