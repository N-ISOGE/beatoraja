package bms.player.beatoraja.skin.lua;

import bms.player.beatoraja.skin.SkinPathPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.function.Supplier;

import org.luaj.vm2.LuaError;

final class SkinLuaPathResolver {

	private final Supplier<Path> skinDirectorySupplier;

	private final boolean allowJunctions;

	SkinLuaPathResolver(Supplier<Path> skinDirectorySupplier) {
		this(skinDirectorySupplier, true);
	}

	SkinLuaPathResolver(Supplier<Path> skinDirectorySupplier, boolean allowJunctions) {
		this.skinDirectorySupplier = skinDirectorySupplier;
		this.allowJunctions = allowJunctions;
	}

	Path resolve(String pathText) {
		Path root = skinDirectorySupplier.get();
		if (root != null && Files.isSymbolicLink(root)) throw new LuaError("skin symbolic link access denied");
		try {
			return allowJunctions ? SkinPathPolicy.resolveAllowingJunctions(root, pathText) : SkinPathPolicy.resolve(root, pathText);
		} catch (IOException e) {
			throw new LuaError(e.getMessage());
		}
	}
}
