package cc.iccmc.epassnext.manager.material.pass

import android.content.res.AssetManager
import java.io.File

internal object C8Assets {
    private const val ASSET_DIR = "material_editor/c8"

    @Volatile
    private var cached: C8AssetSet? = null

    fun fromAssetManager(assets: AssetManager): C8AssetSet {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            return PassArtwork.loadSet { name ->
                assets.open("$ASSET_DIR/$name").use { it.readBytes() }
            }.also { cached = it }
        }
    }

    fun fromDirectory(dir: File): C8AssetSet = PassArtwork.loadSet { File(dir, it).readBytes() }
}
