package bms.player.beatoraja.skin.lua;

import bms.player.beatoraja.skin.SkinPathPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.function.Supplier;

import org.luaj.vm2.LuaError;

final class SkinLuaPathResolver {

	private final Supplier<Path> skinDirectorySupplier;

	SkinLuaPathResolver(Supplier<Path> skinDirectorySupplier) {
		this.skinDirectorySupplier = skinDirectorySupplier;
	}

	Path resolve(String pathText) {
		Path root = skinDirectorySupplier.get();
		if (root != null && Files.isSymbolicLink(root)) throw new LuaError("skin symbolic link access denied");
		try {
			return SkinPathPolicy.resolve(root, pathText);
		} catch (IOException e) {
			throw new LuaError(e.getMessage());
		}
	}
}
