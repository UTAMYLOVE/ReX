package io.github.xeno_hf.rex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import okio.Path.Companion.toPath
import xb.container.ContainerDirs
import xb.container.DefinitionPack
import xb.container.KeyText
import xb.container.TuneContainer
import xb.container.XTuneImportException
import xb.container.XTunePackage

/**
 * 使用者自己的 XTune 安裝檔匯入的金鑰與定義檔（同 XB：App 不帶金鑰、不帶定義檔）。
 * 金鑰存在 [SecretStore]（Android Keystore／iOS Keychain），定義檔照原樣（加密的仍加密）放 App 私有資料夾。
 *
 * 有了這些，手機自己就能做調校包（不必先跟 XB 同步）：連網時用官方原廠檔當範本（[xb.container.TunePackFiles]），
 * 沒網路時用 XTune 的版型加上 ECU 讀到的 IO 設定；也能把讀回的調校存成 XTune／XB 打得開的加密調校檔。
 */
class XTuneDefs(private val platform: Platform, private val log: (String) -> Unit) {
    class Summary(val definitions: Int, val keys: Boolean, val platforms: List<String>)

    private val dir: Path get() = Path(platform.filesDir, "xtune-definitions")
    private val okioDir get() = dir.toString().toPath()

    init {
        // 官方原廠檔與清單的快取放 App 私有資料夾
        if (ContainerDirs.configOverride == null) ContainerDirs.configOverride = Path(platform.filesDir, "xb").toString().toPath()
    }

    private val _summary = MutableStateFlow(summary())
    val summary: StateFlow<Summary> = _summary

    private fun summary(): Summary {
        val p = DefinitionPack(okioDir, ::container)
        return Summary(Fs.list(dir).size, keys() != null, p.platforms.map { it.display })
    }

    private fun keys() = platform.secrets.get(SLOT)?.let(KeyText::fromFile)

    /** 解定義檔與調校檔用的容器；還沒匯入是 null。 */
    fun container(): TuneContainer? = keys()?.let { TuneContainer(it.key1, it.key2) }

    /** 匯入過、而且至少有一個平台的定義檔加刻度表才給。 */
    fun pack(): DefinitionPack? = if (keys() == null) null else DefinitionPack(okioDir, ::container).takeIf { it.complete }

    /**
     * 匯入 [file]（使用者選的 XTune 安裝檔，已複製到 App 私有資料夾）：讀金鑰、用同一份安裝檔裡的加密檔解一次確認，
     * 再把定義檔寫進來。只讀檔案內容，不執行安裝檔裡的程式。回 null＝成功，否則原因。[file] 用完就刪。
     */
    suspend fun import(file: Path): String? = withContext(Dispatchers.Default) {
        try {
            val r = XTunePackage.read(file.toString().toPath())
            // 金鑰先存好才動定義檔：存不成（Keychain／Keystore 失敗）就什麼都不換，不會留下新定義檔配舊金鑰
            if (!platform.secrets.put(KeyText.toFile(r.keys), SLOT)) throw XTuneImportException("The keys could not be stored on this phone; nothing was imported")
            val n = XTunePackage.installDefinitions(r, okioDir)
            _summary.value = summary()
            null.also { log("XTune import: $n definitions, keys verified") }
        } catch (e: XTuneImportException) {
            e.message ?: "import failed"
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.message ?: e::class.simpleName ?: "import failed"
        } finally {
            Fs.delete(file)
        }
    }

    companion object {
        const val SLOT = "xtune_keys"
    }
}
