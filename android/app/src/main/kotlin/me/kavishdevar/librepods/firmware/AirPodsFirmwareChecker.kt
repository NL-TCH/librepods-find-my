/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.firmware

import android.content.Context
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.ConnectionState
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Comparable Apple AirPods firmware build identifier (e.g. `8B34` <-> `8.1.34.0`, `9B47` <-> `9.1.47.0`).
 */
data class AirPodsBuildVersion(
    val major: Int,
    val trainIndex: Int, // 0 = 'A', 1 = 'B', ..., 25 = 'Z'
    val release: Int,
    val build: Int = 0,
    val rawLabel: String = formatBuild(major, trainIndex, release)
) : Comparable<AirPodsBuildVersion> {

    val displayBuild: String
        get() = formatBuild(major, trainIndex, release)

    val dottedString: String
        get() = "$major.$trainIndex.$release.$build"

    override fun compareTo(other: AirPodsBuildVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (trainIndex != other.trainIndex) return trainIndex.compareTo(other.trainIndex)
        if (release != other.release) return release.compareTo(other.release)
        return build.compareTo(other.build)
    }

    companion object {
        private val BUILD_REGEX = Regex("^(\\d+)([A-Za-z])(\\d+)[A-Za-z]?$")

        fun formatBuild(major: Int, trainIndex: Int, release: Int): String {
            val letter = if (trainIndex in 0..25) ('A' + trainIndex) else '?'
            return "${major}${letter}${release}"
        }

        /** Parses an Apple build label such as `9B47`, `8B34`, `9A348`, `6F25`. */
        fun parseBuildLabel(label: String?): AirPodsBuildVersion? {
            val trimmed = label?.trim().orEmpty()
            val m = BUILD_REGEX.matchEntire(trimmed) ?: return null
            val major = m.groupValues[1].toIntOrNull() ?: return null
            val letter = m.groupValues[2].uppercase(Locale.US)[0]
            val trainIndex = (letter - 'A').takeIf { it in 0..25 } ?: return null
            val release = m.groupValues[3].toIntOrNull() ?: return null
            return AirPodsBuildVersion(
                major = major,
                trainIndex = trainIndex,
                release = release,
                rawLabel = trimmed.uppercase(Locale.US)
            )
        }

        /** Parses a 4x uint32 big-endian UARP version payload (16 bytes). */
        fun fromUarpQuad(major: Int, minor: Int, release: Int, build: Int): AirPodsBuildVersion? {
            if (major <= 0 || major > 99) return null
            if (minor !in 0..25) return null
            if (release < 0 || release > 9999) return null
            return AirPodsBuildVersion(
                major = major,
                trainIndex = minor,
                release = release,
                build = build
            )
        }
    }
}

data class ComponentFirmwareStatus(
    val title: String,
    val installedBuild: String?,
    val installedDetail: String?,
    val stagedBuild: String? = null,
    val latestBuild: String?,
    val latestTrain: String? = null,
    val sourceLabel: String,
    val updateAvailable: Boolean,
    val isUpToDate: Boolean,
    val hint: String? = null
)

data class FirmwareCheckResult(
    val modelName: String,
    val modelNumber: String,
    val buds: ComponentFirmwareStatus,
    val case: ComponentFirmwareStatus?,
    val anyUpdateAvailable: Boolean,
    val allUpToDate: Boolean,
    val uarpProtocolVersion: Int? = null,
    val errorMessage: String? = null,
    val checkedAtMs: Long = System.currentTimeMillis()
)

/**
 * Strictly **READ-ONLY** AirPods & Charging Case firmware update checker (Phase 1).
 *
 * - Queries connected AirPods over AACP `0x4F` (`UARP_DATA`) using read-only discovery & info tags
 *   (`Sync`, `VersionDiscovery`, `InfoRequest` tags 2/5/6, `DiscoverDownstream` + relayed `InfoRequest`
 *   for the Charging Case when reachable). Never sends offer, data, or apply opcodes.
 * - Fetches Apple's official public firmware catalog XML from `mesu.apple.com` and compares both
 *   AirPods and Charging Case versions against the latest Apple release.
 * - Caches the last live UARP-verified Buds & Case firmware per device MAC so versions remain
 *   visible even when the AirPods are out of the Case or temporarily disconnected.
 */
object AirPodsFirmwareChecker {
    private const val TAG = "AirPodsFirmwareChecker"
    private const val CACHE_PREFS = "airpods_firmware_cache_v1"
    private const val CATALOG_TTL_MS = 15 * 60_000L
    private const val UARP_PROBE_TIMEOUT_MS = 2_400L

    // Read-only UARP L3 message types (6-byte BE header: type u16, payloadLen u16, msgId u16)
    private const val UARP_SYNC = 0x0000
    private const val UARP_VERSION_REQ = 0x0001
    private const val UARP_VERSION_RESP = 0x0002
    private const val UARP_INFO_REQ = 0x0003
    private const val UARP_INFO_RESP = 0x0004
    private const val UARP_DISCOVER_DOWNSTREAM = 0x0015
    private const val UARP_DISCOVER_DOWNSTREAM_ACK = 0x0016
    private const val UARP_DOWNSTREAM_ADDED = 0x0017
    private const val UARP_DOWNSTREAM_ADDED_ACK = 0x0018
    private const val UARP_DOWNSTREAM_RELAY = 0x001B

    // UARP Accessory Information Tags
    private const val TAG_MODEL_NAME = 2
    private const val TAG_ACTIVE_FW = 5
    private const val TAG_STAGED_FW = 6

    private data class CatalogSpec(
        val budsCatalogUrl: String,
        val caseCatalogUrl: String? = null,
        val hasSeparateCaseFirmware: Boolean = caseCatalogUrl != null
    )

    private data class CatalogEntry(
        val build: String,
        val parsed: AirPodsBuildVersion?,
        val trainName: String?,
        val majorInt: Int?
    )

    private data class CachedCatalog(
        val entry: CatalogEntry,
        val fetchedAtMs: Long
    )

    private data class UarpProbeResult(
        val protocolVersion: Int? = null,
        val budsActive: AirPodsBuildVersion? = null,
        val budsStaged: AirPodsBuildVersion? = null,
        val caseActive: AirPodsBuildVersion? = null,
        val caseModel: String? = null
    )

    private val catalogCache = ConcurrentHashMap<String, CachedCatalog>()
    private val _liveLogs = MutableStateFlow<List<String>>(emptyList())
    val liveLogs: StateFlow<List<String>> = _liveLogs.asStateFlow()

    fun clearLogs() {
        _liveLogs.value = emptyList()
    }

    private fun appendLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        Log.i(TAG, line)
        synchronized(_liveLogs) {
            _liveLogs.value = (_liveLogs.value + "$ts  $line").takeLast(80)
        }
    }

    /**
     * Runs a read-only firmware check for [device] (or offline using [fallbackMetadata] / [macKey]).
     */
    suspend fun checkFirmware(
        context: Context,
        device: AppleDevice?,
        fallbackMetadata: AppleMetadata? = device?.metadata?.value,
        macKey: String? = device?.macAddress?.value,
        forceCatalogRefresh: Boolean = false
    ): FirmwareCheckResult = withContext(Dispatchers.IO) {
        val metadata = device?.metadata?.value ?: fallbackMetadata ?: AppleMetadata()
        val model = resolveModel(metadata)
        val spec = AirPodsSpecs.getSpec(model)
        val catalogSpec = catalogSpecFor(model, metadata.modelNumber)
        val normalizedMac = macKey?.uppercase(Locale.US)

        appendLog("=== Firmware Check START (model=${spec.name}/${metadata.modelNumber}, connected=${device?.connectionState?.value}) ===")

        // Run read-only UARP probe (if connected) and Apple catalog fetches in parallel
        val (l2capProbe, budsCatalog, caseCatalog, catalogError) = coroutineScope {
            val probeDeferred = async {
                if (device != null && device.connectionState.value == ConnectionState.CONNECTED) {
                    appendLog("[L2CAP] Probing Buds via AACP 0x4F UARP…")
                    probeUarpReadOnly(device)
                } else {
                    appendLog("[L2CAP] Skipped (AirPods not connected over AACP)")
                    null
                }
            }
            val budsCatDeferred = async {
                catalogSpec?.budsCatalogUrl?.let { fetchCatalogEntry(it, forceCatalogRefresh) }
            }
            val caseCatDeferred = async {
                catalogSpec?.caseCatalogUrl?.let { fetchCatalogEntry(it, forceCatalogRefresh) }
            }

            val probeRes = probeDeferred.await()
            val budsRes = budsCatDeferred.await()
            val caseRes = caseCatDeferred.await()
            appendLog(
                "[Catalog] Buds=${budsRes?.build ?: "none"} (${budsRes?.trainName ?: "-"}), " +
                    "Case=${caseRes?.build ?: "none"}"
            )
            val err = when {
                catalogSpec == null ->
                    "No public Apple firmware catalog is mapped for ${spec.name} (${metadata.modelNumber.ifBlank { "unknown" }})."
                budsRes == null ->
                    "Could not reach Apple's firmware catalog (mesu.apple.com). Check your internet connection."
                else -> null
            }
            Quad(probeRes, budsRes, caseRes, err)
        }

        // If the Charging Case wasn't reachable over L2CAP (normal while the lid is open, because
        // Apple's AirPods firmware only tunnels the Case over L2CAP after lid-close during an active
        // staging offer), query the Case directly over our encrypted Owner BLE GATT UARP service
        // (4715650b / 94110001) – works even with the lid closed or buds in your ears!
        val hasCase = spec.caseImageRes != null
        val ownerGattCaseVersion: AirPodsBuildVersion? = if (hasCase && l2capProbe?.caseActive == null) {
            val mgr = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
                ?.ownerKeepAliveManager
            if (mgr == null) {
                appendLog("[CaseGATT] OwnerKeepAliveManager unavailable")
                null
            } else {
                appendLog("[CaseGATT] Querying Charging Case UARP (4715650b/94110001) over Owner BLE GATT…")
                val quad = mgr.readCaseFirmwareOverOwnerGatt(onLog = ::appendLog)
                if (quad != null && quad.size == 4) {
                    val v = AirPodsBuildVersion.fromUarpQuad(quad[0], quad[1], quad[2], quad[3])
                    appendLog("[CaseGATT] Parsed Case FW: ${v?.displayBuild} (${quad.joinToString(".")})")
                    v
                } else {
                    appendLog("[CaseGATT] No Case firmware version returned")
                    null
                }
            }
        } else {
            null
        }

        val probe: UarpProbeResult? = when {
            l2capProbe != null && ownerGattCaseVersion != null ->
                l2capProbe.copy(caseActive = ownerGattCaseVersion)
            l2capProbe != null -> l2capProbe
            ownerGattCaseVersion != null -> UarpProbeResult(caseActive = ownerGattCaseVersion)
            else -> null
        }

        // Persist newly read live UARP values per device MAC
        if (normalizedMac != null && probe != null) {
            saveCachedVersions(context, normalizedMac, probe)
        }
        val cached = normalizedMac?.let { loadCachedVersions(context, it) }

        // Resolve Buds installed version (Live UARP -> Cached UARP -> InformationPacket 0x1D fallback)
        val budsInstalledParsed: AirPodsBuildVersion?
        val budsInstalledDisplay: String?
        val budsInstalledDetail: String?
        val budsSource: String
        val budsStagedDisplay: String? = probe?.budsStaged?.displayBuild

        when {
            probe?.budsActive != null -> {
                budsInstalledParsed = probe.budsActive
                budsInstalledDisplay = probe.budsActive.displayBuild
                budsInstalledDetail = probe.budsActive.dottedString
                budsSource = "Live (UARP)"
            }
            cached?.budsActive != null -> {
                budsInstalledParsed = cached.budsActive
                budsInstalledDisplay = cached.budsActive.displayBuild
                budsInstalledDetail = cached.budsActive.dottedString
                budsSource = "Cached (UARP)"
            }
            else -> {
                val fromInfo = parseInfoPacketVersion(metadata)
                budsInstalledParsed = fromInfo
                budsInstalledDisplay = fromInfo?.displayBuild
                    ?: metadata.version3.takeIf { it.isNotBlank() }
                    ?: metadata.version1.takeIf { it.isNotBlank() }
                budsInstalledDetail = metadata.version1.takeIf {
                    it.isNotBlank() && it != budsInstalledDisplay
                }
                budsSource = if (budsInstalledDisplay != null) "Device Info" else "Unavailable"
            }
        }

        val budsLatest = budsCatalog?.parsed
        val budsUpToDate: Boolean
        val budsUpdateAvail: Boolean
        if (budsInstalledParsed != null && budsLatest != null) {
            budsUpdateAvail = budsLatest > budsInstalledParsed
            budsUpToDate = budsLatest <= budsInstalledParsed
        } else if (budsCatalog != null && isPackedVersionMatchingCatalog(metadata.version1, budsCatalog)) {
            budsUpdateAvail = false
            budsUpToDate = true
        } else {
            budsUpdateAvail = false
            budsUpToDate = false
        }

        val budsStatus = ComponentFirmwareStatus(
            title = "AirPods",
            installedBuild = budsInstalledDisplay,
            installedDetail = budsInstalledDetail,
            stagedBuild = budsStagedDisplay,
            latestBuild = budsCatalog?.build,
            latestTrain = budsCatalog?.trainName,
            sourceLabel = budsSource,
            updateAvailable = budsUpdateAvail,
            isUpToDate = budsUpToDate,
            hint = when {
                budsInstalledDisplay == null -> "Connect your AirPods to read their current firmware version."
                budsStagedDisplay != null && budsStagedDisplay != budsInstalledDisplay ->
                    "Version $budsStagedDisplay is already staged – close the Case while charging to finish installing."
                else -> null
            }
        )

        // Resolve Charging Case status (for models with a firmware-bearing Case)
        val caseStatus: ComponentFirmwareStatus? = if (hasCase) {
            val caseInstalledParsed: AirPodsBuildVersion?
            val caseInstalledDisplay: String?
            val caseInstalledDetail: String?
            val caseSource: String

            when {
                ownerGattCaseVersion != null -> {
                    caseInstalledParsed = ownerGattCaseVersion
                    caseInstalledDisplay = ownerGattCaseVersion.displayBuild
                    caseInstalledDetail = ownerGattCaseVersion.dottedString
                    caseSource = "Live (Owner BLE GATT)"
                }
                l2capProbe?.caseActive != null -> {
                    caseInstalledParsed = l2capProbe.caseActive
                    caseInstalledDisplay = l2capProbe.caseActive.displayBuild
                    caseInstalledDetail = l2capProbe.caseActive.dottedString
                    caseSource = "Live (UARP Relay)"
                }
                cached?.caseActive != null -> {
                    caseInstalledParsed = cached.caseActive
                    caseInstalledDisplay = cached.caseActive.displayBuild
                    caseInstalledDetail = cached.caseActive.dottedString
                    caseSource = "Cached (UARP)"
                }
                else -> {
                    caseInstalledParsed = null
                    caseInstalledDisplay = null
                    caseInstalledDetail = null
                    caseSource = "Not read yet"
                }
            }

            // Use Case-specific catalog if Apple publishes one (Pro 2 USB-C A2968 / Pro 3 A3122),
            // otherwise fall back to Buds catalog build as reference where Apple ships matching trains.
            val effectiveCaseCatalog = caseCatalog ?: budsCatalog
            val caseLatest = effectiveCaseCatalog?.parsed
            val caseUpdateAvail = caseInstalledParsed != null && caseLatest != null && caseLatest > caseInstalledParsed
            val caseUpToDate = caseInstalledParsed != null && caseLatest != null && caseLatest <= caseInstalledParsed

            val ownerGattReady = me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled &&
                me.kavishdevar.librepods.debug.FindMyKeyVault(context).exists()

            ComponentFirmwareStatus(
                title = "Charging Case",
                installedBuild = caseInstalledDisplay,
                installedDetail = caseInstalledDetail,
                latestBuild = effectiveCaseCatalog?.build,
                latestTrain = effectiveCaseCatalog?.trainName,
                sourceLabel = caseSource,
                updateAvailable = caseUpdateAvail,
                isUpToDate = caseUpToDate,
                hint = if (caseInstalledDisplay == null) {
                    if (ownerGattReady) {
                        "Could not reach Charging Case over Owner BLE GATT. Move the Case closer or briefly open the lid and check again."
                    } else {
                        "Reading Charging Case firmware requires Owner BLE GATT (Act as an Apple device + Find My keys), as AirPods do not report Case firmware over L2CAP while open."
                    }
                } else {
                    null
                }
            )
        } else {
            null
        }

        val anyUpdate = budsStatus.updateAvailable || (caseStatus?.updateAvailable == true)
        val allUpToDate = !anyUpdate && budsStatus.isUpToDate &&
            (caseStatus == null || caseStatus.installedBuild == null || caseStatus.isUpToDate)

        FirmwareCheckResult(
            modelName = spec.name,
            modelNumber = metadata.modelNumber,
            buds = budsStatus,
            case = caseStatus,
            anyUpdateAvailable = anyUpdate,
            allUpToDate = allUpToDate,
            uarpProtocolVersion = probe?.protocolVersion,
            errorMessage = catalogError,
            checkedAtMs = System.currentTimeMillis()
        )
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun resolveModel(metadata: AppleMetadata): AirPodsModel {
        if (metadata.model != AirPodsModel.UNKNOWN) return metadata.model
        if (metadata.modelNumber.isNotBlank()) {
            val fromNum = AirPodsModel.fromModelNumber(metadata.modelNumber)
            if (fromNum != AirPodsModel.UNKNOWN) return fromNum
        }
        return AirPodsModel.UNKNOWN
    }

    private fun catalogSpecFor(model: AirPodsModel, modelNumber: String): CatalogSpec? {
        val mNum = modelNumber.uppercase(Locale.US)
        return when {
            model == AirPodsModel.AIRPODS_PRO_3 || mNum in setOf("A3063", "A3064", "A3065") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A3064/com_apple_MobileAsset_UARP_A3064.xml",
                    caseCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A3122/com_apple_MobileAsset_UARP_A3122.xml"
                )
            model == AirPodsModel.AIRPODS_PRO_2_USBC || mNum in setOf("A3047", "A3048", "A3049") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A3048/com_apple_MobileAsset_UARP_A3048.xml",
                    caseCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A2968/com_apple_MobileAsset_UARP_A2968.xml"
                )
            model == AirPodsModel.AIRPODS_PRO_2_LIGHTNING || mNum in setOf("A2698", "A2699", "A2618") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A2618/com_apple_MobileAsset_UARP_A2618.xml"
                )
            model == AirPodsModel.AIRPODS_4_ANC || mNum in setOf("A3055", "A3056", "A3057") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A3056/com_apple_MobileAsset_UARP_A3056.xml"
                )
            model == AirPodsModel.AIRPODS_4 || mNum in setOf("A3050", "A3053", "A3054") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_UARP_A3053/com_apple_MobileAsset_UARP_A3053.xml"
                )
            model == AirPodsModel.AIRPODS_3 || mNum in setOf("A2564", "A2565") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_MobileAccessoryUpdate_A2564_EA/com_apple_MobileAsset_MobileAccessoryUpdate_A2564_EA.xml"
                )
            model == AirPodsModel.AIRPODS_PRO_1 || mNum in setOf("A2083", "A2084") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_MobileAccessoryUpdate_A2084_EA/com_apple_MobileAsset_MobileAccessoryUpdate_A2084_EA.xml"
                )
            model == AirPodsModel.AIRPODS_2 || mNum in setOf("A2031", "A2032") ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_MobileAccessoryUpdate_A2032_EA/com_apple_MobileAsset_MobileAccessoryUpdate_A2032_EA.xml"
                )
            model == AirPodsModel.AIRPODS_MAX_LIGHTNING || mNum == "A2096" ->
                CatalogSpec(
                    budsCatalogUrl = "https://mesu.apple.com/assets/com_apple_MobileAsset_MobileAccessoryUpdate_A2096_EA/com_apple_MobileAsset_MobileAccessoryUpdate_A2096_EA.xml",
                    hasSeparateCaseFirmware = false
                )
            else -> null
        }
    }

    /**
     * Parses a human build string directly from `InformationPacket` if present (older AirPods models
     * report strings like `6F21` or `7B21` directly in `version1`/`version3`).
     */
    private fun parseInfoPacketVersion(metadata: AppleMetadata): AirPodsBuildVersion? {
        return AirPodsBuildVersion.parseBuildLabel(metadata.version3)
            ?: AirPodsBuildVersion.parseBuildLabel(metadata.version1)
            ?: AirPodsBuildVersion.parseBuildLabel(metadata.version2)
    }

    /**
     * Fallback check for packed `2A26` firmware revision strings (e.g. `91.3431046004000000.29` where
     * `91` = major `9`, train `1` (`B`)). Used only when live UARP could not be probed.
     */
    private fun isPackedVersionMatchingCatalog(version1: String, catalog: CatalogEntry): Boolean {
        val majorStr = version1.substringBefore('.').trim()
        val majorInt = majorStr.toIntOrNull() ?: return false
        val catMajor = catalog.majorInt ?: return false
        return majorInt == catMajor && version1.contains('.')
    }

    // ────────────────────────── Apple mesu.apple.com XML Catalog ──────────────────────────

    private fun fetchCatalogEntry(url: String, forceRefresh: Boolean): CatalogEntry? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = catalogCache[url]
            if (cached != null && (now - cached.fetchedAtMs) < CATALOG_TTL_MS) {
                return cached.entry
            }
        }
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7_000
                readTimeout = 7_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MobileAsset/1.0")
            }
            try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    Log.w(TAG, "Catalog HTTP ${conn.responseCode} for $url")
                    return@runCatching null
                }
                val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val entry = parseAppleCatalogXml(xml)
                if (entry != null) {
                    catalogCache[url] = CachedCatalog(entry, now)
                    Log.i(TAG, "Apple catalog ${url.substringAfterLast('/')}: Build=${entry.build} train=${entry.trainName}")
                }
                entry
            } finally {
                conn.disconnect()
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed fetching catalog $url: ${e.message}")
        }.getOrNull()
    }

    private fun parseAppleCatalogXml(xml: String): CatalogEntry? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))

        var inAssetsArray = false
        var arrayDepth = 0
        var inAssetDict = false
        var dictDepth = 0
        var currentKey: String? = null

        var curBuild: String? = null
        var curTrain: String? = null
        var curMajor: Int? = null
        var curMinor: Int? = null
        var curRelease: Int? = null
        var curBuildNum: Int? = null

        val candidates = mutableListOf<CatalogEntry>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "key" -> {
                            currentKey = parser.nextText().trim()
                        }
                        "array" -> {
                            if (currentKey == "Assets" && !inAssetsArray) {
                                inAssetsArray = true
                                arrayDepth = parser.depth
                            }
                        }
                        "dict" -> {
                            if (inAssetsArray && !inAssetDict && parser.depth == arrayDepth + 1) {
                                inAssetDict = true
                                dictDepth = parser.depth
                                curBuild = null
                                curTrain = null
                                curMajor = null
                                curMinor = null
                                curRelease = null
                                curBuildNum = null
                            }
                        }
                        "string" -> {
                            if (inAssetDict && parser.depth == dictDepth + 1) {
                                val text = parser.nextText().trim()
                                when (currentKey) {
                                    "Build" -> curBuild = text
                                    "TrainName" -> curTrain = text
                                }
                                currentKey = null
                            }
                        }
                        "integer" -> {
                            if (inAssetDict && parser.depth == dictDepth + 1) {
                                val raw = parser.nextText().trim()
                                when (currentKey) {
                                    "FirmwareVersionMajor" -> curMajor = raw.toIntOrNull()
                                    "FirmwareVersionMinor" -> curMinor = raw.toIntOrNull()
                                    "FirmwareVersionRelease" -> curRelease = raw.toIntOrNull()
                                    "FirmwareVersionBuild" -> curBuildNum = raw.toIntOrNull()
                                }
                                currentKey = null
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "dict" -> {
                            if (inAssetDict && parser.depth == dictDepth) {
                                inAssetDict = false
                                val b = curBuild
                                if (!b.isNullOrBlank()) {
                                    val parsed = AirPodsBuildVersion.parseBuildLabel(b)
                                        ?: if (curMajor != null && curMinor != null && curRelease != null) {
                                            AirPodsBuildVersion.fromUarpQuad(
                                                curMajor,
                                                curMinor,
                                                curRelease,
                                                curBuildNum ?: 0
                                            )
                                        } else null
                                    candidates += CatalogEntry(
                                        build = b,
                                        parsed = parsed,
                                        trainName = curTrain,
                                        majorInt = curMajor
                                    )
                                }
                            }
                        }
                        "array" -> {
                            if (inAssetsArray && parser.depth == arrayDepth) {
                                inAssetsArray = false
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }

        return candidates.maxWithOrNull { a, b ->
            when {
                a.parsed != null && b.parsed != null -> a.parsed.compareTo(b.parsed)
                a.parsed != null -> 1
                b.parsed != null -> -1
                else -> a.build.compareTo(b.build)
            }
        }
    }

    // ────────────────────────── Read-Only UARP over AACP 0x4F ──────────────────────────

    private suspend fun probeUarpReadOnly(device: AppleDevice): UarpProbeResult? {
        val msgIdCounter = AtomicInteger(1)
        val syncDone = CompletableDeferred<Unit>()
        val versionDone = CompletableDeferred<Int>()
        val budsActiveDone = CompletableDeferred<AirPodsBuildVersion?>()
        val budsStagedDone = CompletableDeferred<AirPodsBuildVersion?>()
        val downstreamIds = ConcurrentHashMap.newKeySet<Int>()

        val caseActiveVersion = AtomicReference<AirPodsBuildVersion?>(null)
        val caseModelName = AtomicReference<String?>(null)
        val caseInfoReceived = CompletableDeferred<Unit>()

        val downstreamMsgCounters = ConcurrentHashMap<Int, AtomicInteger>()

        fun nextId() = msgIdCounter.getAndIncrement() and 0xFFFF
        fun nextDownstreamId(ep: Int) =
            downstreamMsgCounters.computeIfAbsent(ep) { AtomicInteger(1) }.getAndIncrement() and 0xFFFF

        fun sendDownstreamInfoQueries(ep: Int) {
            // Strictly read-only: Sync -> VersionDiscovery -> Info(Model) & Info(Active FW)
            device.aacp.sendUarpMessage(
                buildRelay(nextId(), ep, buildUarp(UARP_SYNC, nextDownstreamId(ep), ByteArray(0)))
            )
            device.aacp.sendUarpMessage(
                buildRelay(nextId(), ep, buildUarp(UARP_VERSION_REQ, nextDownstreamId(ep), u16Be(6)))
            )
            device.aacp.sendUarpMessage(
                buildRelay(nextId(), ep, buildUarp(UARP_INFO_REQ, nextDownstreamId(ep), u32Be(TAG_MODEL_NAME)))
            )
            device.aacp.sendUarpMessage(
                buildRelay(nextId(), ep, buildUarp(UARP_INFO_REQ, nextDownstreamId(ep), u32Be(TAG_ACTIVE_FW)))
            )
        }

        val listener: (ByteArray) -> Unit = { msg ->
            if (msg.size >= 6) {
                val type = readU16Be(msg, 0)
                when (type) {
                    UARP_SYNC -> syncDone.complete(Unit)

                    UARP_VERSION_RESP -> {
                        if (msg.size >= 10) {
                            val status = readU16Be(msg, 6)
                            val ver = readU16Be(msg, 8)
                            if (status == 0) {
                                versionDone.complete(ver)
                            }
                        }
                    }

                    UARP_INFO_RESP -> {
                        parseInfoResponse(msg)?.let { (tag, bytes) ->
                            when (tag) {
                                TAG_ACTIVE_FW -> {
                                    val ver = parseUarpVersionPayload(bytes)
                                    appendLog("[L2CAP] Buds Active FW: ${ver?.displayBuild} (${ver?.dottedString})")
                                    budsActiveDone.complete(ver)
                                }
                                TAG_STAGED_FW -> {
                                    val ver = parseUarpVersionPayload(bytes)
                                    appendLog("[L2CAP] Buds Staged FW: ${ver?.displayBuild ?: "none"}")
                                    budsStagedDone.complete(ver)
                                }
                            }
                        }
                    }

                    UARP_DOWNSTREAM_ADDED -> {
                        if (msg.size >= 8) {
                            val epId = readU16Be(msg, 6)
                            Log.i(TAG, "UARP Downstream Added: endpoint=$epId")
                            // Acknowledge Downstream Added (0x18: status=0, id=epId)
                            device.aacp.sendUarpMessage(
                                buildUarp(UARP_DOWNSTREAM_ADDED_ACK, nextId(), u16Be(0) + u16Be(epId))
                            )
                            if (downstreamIds.add(epId)) {
                                // Endpoint 1 is typically the Charging Case; query all downstream endpoints read-only
                                sendDownstreamInfoQueries(epId)
                            }
                        }
                    }

                    UARP_DOWNSTREAM_RELAY -> {
                        if (msg.size >= 14) {
                            val epId = readU16Be(msg, 6)
                            val inner = msg.copyOfRange(8, msg.size)
                            val innerType = readU16Be(inner, 0)
                            if (innerType == UARP_INFO_RESP) {
                                parseInfoResponse(inner)?.let { (tag, bytes) ->
                                    when (tag) {
                                        TAG_MODEL_NAME -> {
                                            val modelStr = bytes.decodeToString().trim('\u0000', ' ')
                                            appendLog("[L2CAP] Downstream[$epId] Model: $modelStr")
                                            if (epId == 1 || modelStr.contains("Case", ignoreCase = true) ||
                                                modelStr.startsWith("A31", ignoreCase = true) ||
                                                modelStr.startsWith("A29", ignoreCase = true)
                                            ) {
                                                caseModelName.set(modelStr)
                                            }
                                        }
                                        TAG_ACTIVE_FW -> {
                                            val ver = parseUarpVersionPayload(bytes)
                                            val isCaseEndpoint = epId == 1 ||
                                                caseModelName.get()?.let {
                                                    it.contains("Case", ignoreCase = true) ||
                                                        it.startsWith("A31", ignoreCase = true) ||
                                                        it.startsWith("A29", ignoreCase = true)
                                                } == true
                                            if (isCaseEndpoint) {
                                                appendLog("[L2CAP] Downstream[$epId] (Charging Case) Active FW: ${ver?.displayBuild} (${ver?.dottedString})")
                                                if (ver != null) {
                                                    caseActiveVersion.set(ver)
                                                    caseInfoReceived.complete(Unit)
                                                }
                                            } else {
                                                appendLog("[L2CAP] Downstream[$epId] (Other Earbud) Active FW: ${ver?.displayBuild} (${ver?.dottedString})")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        device.aacp.addUarpListener(listener)
        try {
            // 1. Sync
            if (!device.aacp.sendUarpMessage(buildUarp(UARP_SYNC, nextId(), ByteArray(0)))) {
                return null
            }
            withTimeoutOrNull(800L) { syncDone.await() } ?: run {
                Log.d(TAG, "UARP Sync timed out (model may not support UARP over 0x4F)")
                return null
            }

            // 2. Version Discovery (propose v6)
            device.aacp.sendUarpMessage(buildUarp(UARP_VERSION_REQ, nextId(), u16Be(6)))
            val protoVer = withTimeoutOrNull(700L) { versionDone.await() }

            // 3. Query Active FW (tag 5), Staged FW (tag 6) & Discover Downstream (0x15)
            device.aacp.sendUarpMessage(buildUarp(UARP_INFO_REQ, nextId(), u32Be(TAG_ACTIVE_FW)))
            device.aacp.sendUarpMessage(buildUarp(UARP_INFO_REQ, nextId(), u32Be(TAG_STAGED_FW)))
            device.aacp.sendUarpMessage(buildUarp(UARP_DISCOVER_DOWNSTREAM, nextId(), ByteArray(0)))

            val budsActive = withTimeoutOrNull(900L) { budsActiveDone.await() }
            val budsStaged = withTimeoutOrNull(450L) { budsStagedDone.await() }

            // Brief window for any downstream Case relay reply (when buds are inside the Case)
            if (caseActiveVersion.get() == null) {
                withTimeoutOrNull(700L) {
                    if (downstreamIds.isEmpty()) delay(350L)
                    if (downstreamIds.isNotEmpty()) {
                        caseInfoReceived.await()
                    }
                }
            }

            return UarpProbeResult(
                protocolVersion = protoVer,
                budsActive = budsActive,
                budsStaged = budsStaged,
                caseActive = caseActiveVersion.get(),
                caseModel = caseModelName.get()
            )
        } catch (e: Exception) {
            Log.w(TAG, "Read-only UARP probe failed: ${e.message}")
            return null
        } finally {
            device.aacp.removeUarpListener(listener)
        }
    }

    private fun buildUarp(type: Int, msgId: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(6 + payload.size)
        out[0] = ((type ushr 8) and 0xFF).toByte()
        out[1] = (type and 0xFF).toByte()
        out[2] = ((payload.size ushr 8) and 0xFF).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        out[4] = ((msgId ushr 8) and 0xFF).toByte()
        out[5] = (msgId and 0xFF).toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, 6, payload.size)
        }
        return out
    }

    private fun buildRelay(msgId: Int, downstreamId: Int, innerMsg: ByteArray): ByteArray {
        val payload = ByteArray(2 + innerMsg.size)
        payload[0] = ((downstreamId ushr 8) and 0xFF).toByte()
        payload[1] = (downstreamId and 0xFF).toByte()
        System.arraycopy(innerMsg, 0, payload, 2, innerMsg.size)
        return buildUarp(UARP_DOWNSTREAM_RELAY, msgId, payload)
    }

    private fun parseInfoResponse(msg: ByteArray): Pair<Int, ByteArray>? {
        if (msg.size < 16) return null
        val status = readU16Be(msg, 6)
        if (status != 0) return null
        val tag = readU32Be(msg, 8)
        val len = readU32Be(msg, 12)
        if (len < 0 || 16 + len > msg.size) return null
        return tag to msg.copyOfRange(16, 16 + len)
    }

    private fun parseUarpVersionPayload(bytes: ByteArray): AirPodsBuildVersion? {
        if (bytes.size < 16) return null
        // All-0xFF or all-0x00 means "none / not staged"
        if (bytes.all { it == 0xFF.toByte() } || bytes.all { it == 0x00.toByte() }) return null
        val major = readU32Be(bytes, 0)
        val minor = readU32Be(bytes, 4)
        val release = readU32Be(bytes, 8)
        val build = readU32Be(bytes, 12)
        return AirPodsBuildVersion.fromUarpQuad(major, minor, release, build)
    }

    private fun u16Be(v: Int): ByteArray = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun u32Be(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private fun readU16Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readU32Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    // ────────────────────────── Local Persistence ──────────────────────────

    private fun saveCachedVersions(context: Context, macUpper: String, probe: UarpProbeResult) {
        val prefs = context.applicationContext.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        probe.budsActive?.let {
            edit.putString("buds_build_$macUpper", it.displayBuild)
            edit.putString("buds_quad_$macUpper", it.dottedString)
        }
        probe.caseActive?.let {
            edit.putString("case_build_$macUpper", it.displayBuild)
            edit.putString("case_quad_$macUpper", it.dottedString)
        }
        edit.apply()
    }

    private fun loadCachedVersions(context: Context, macUpper: String): UarpProbeResult? {
        val prefs = context.applicationContext.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val buds = parseQuadOrBuild(
            prefs.getString("buds_quad_$macUpper", null),
            prefs.getString("buds_build_$macUpper", null)
        )
        val case = parseQuadOrBuild(
            prefs.getString("case_quad_$macUpper", null),
            prefs.getString("case_build_$macUpper", null)
        )
        if (buds == null && case == null) return null
        return UarpProbeResult(budsActive = buds, caseActive = case)
    }

    private fun parseQuadOrBuild(quad: String?, build: String?): AirPodsBuildVersion? {
        if (!quad.isNullOrBlank()) {
            val parts = quad.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size == 4) {
                AirPodsBuildVersion.fromUarpQuad(parts[0], parts[1], parts[2], parts[3])?.let { return it }
            }
        }
        return AirPodsBuildVersion.parseBuildLabel(build)
    }
}
