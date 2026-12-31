package io.spectrafield.research.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.spectrafield.research.BuildConfig
import io.spectrafield.research.model.FullSessionExportBundle
import io.spectrafield.research.model.HardwareDiagnostics
import io.spectrafield.research.model.RoamingBreadcrumb
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object ResearchDataExporter {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun exportAndShareJson(
        context: Context,
        bundle: LoadedSessionBundle,
        hardware: HardwareDiagnostics,
        roamingTrail: List<RoamingBreadcrumb> = emptyList()
    ) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safeTitle = bundle.session.title.replace(Regex("[^A-Za-z0-9_-]"), "_").take(28)
        val file = File(dir, "SpectraField_${safeTitle}_${bundle.session.sessionId.takeLast(6)}.json")

        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val payload = FullSessionExportBundle(
            exportedAtIso = isoFmt.format(Date()),
            appVersion = BuildConfig.VERSION_NAME,
            hardwareSnapshot = hardware,
            session = bundle.session,
            poses = bundle.poses,
            rfObservations = bundle.observations,
            tomographyResult = bundle.tomographyResult,
            roamingTrailSample = roamingTrail.takeLast(1000)
        )
        file.writeText(prettyJson.encodeToString(FullSessionExportBundle.serializer(), payload))
        shareFile(context, file, "application/json", "Export Scientific JSON Bundle")
    }

    fun exportAndShareCsv(
        context: Context,
        bundle: LoadedSessionBundle
    ) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safeTitle = bundle.session.title.replace(Regex("[^A-Za-z0-9_-]"), "_").take(28)
        val file = File(dir, "SpectraField_${safeTitle}_${bundle.session.sessionId.takeLast(6)}.csv")

        val poseById = bundle.poses.associateBy { it.poseId }
        file.bufferedWriter().use { out ->
            out.appendLine(
                "timestamp_ms,pose_id,raw_x_m,raw_y_m,raw_z_m,slam_x_m,slam_y_m,heading_rad,pressure_hpa," +
                    "latitude,longitude,gps_acc_m,speed_mps,mobility_state," +
                    "emitter_id,label,protocol,frequency_mhz,channel_width_mhz,standard,rssi_dbm,tx_power_dbm,rtt_distance_m,rtt_std_m,is_connected"
            )
            for (o in bundle.observations) {
                val p = poseById[o.poseId]
                val safeLabel = "\"${o.label.replace("\"", "\"\"")}\""
                val safeStd = "\"${o.standardLabel.replace("\"", "\"\"")}\""
                out.appendLine(
                    listOf(
                        o.timestampMs,
                        o.poseId,
                        "%.4f".format(Locale.US, p?.rawX ?: 0.0),
                        "%.4f".format(Locale.US, p?.rawY ?: 0.0),
                        "%.4f".format(Locale.US, p?.rawZ ?: 0.0),
                        "%.4f".format(Locale.US, p?.slamX ?: 0.0),
                        "%.4f".format(Locale.US, p?.slamY ?: 0.0),
                        "%.4f".format(Locale.US, p?.headingRad ?: 0.0),
                        p?.pressureHpa?.let { "%.2f".format(Locale.US, it) } ?: "",
                        p?.latitude?.let { "%.7f".format(Locale.US, it) } ?: "",
                        p?.longitude?.let { "%.7f".format(Locale.US, it) } ?: "",
                        p?.gpsAccuracyMeters?.let { "%.1f".format(Locale.US, it) } ?: "",
                        p?.speedMps?.let { "%.2f".format(Locale.US, it) } ?: "",
                        p?.mobilityState?.name ?: "",
                        o.emitterId,
                        safeLabel,
                        o.protocol.name,
                        o.frequencyMhz,
                        o.channelWidthMhz,
                        safeStd,
                        o.rssiDbm,
                        o.advertisedTxPowerDbm ?: "",
                        o.rttDistanceMeters?.let { "%.3f".format(Locale.US, it) } ?: "",
                        o.rttStdDevMeters?.let { "%.3f".format(Locale.US, it) } ?: "",
                        if (o.isConnectedLink) 1 else 0
                    ).joinToString(",")
                )
            }
        }
        shareFile(context, file, "text/csv", "Export Tidy RF + GNSS Trajectory CSV")
    }

    private fun shareFile(context: Context, file: File, mimeType: String, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}
