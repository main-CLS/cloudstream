package com.lagradost.cloudstream3.telegram

import android.app.Activity
import android.content.Context
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.R
import kotlinx.serialization.json.Json

internal object MediaSettings {
    private const val KEY = "media_options_v1"
    private fun prefs(context: Context) = context.getSharedPreferences("telegram_display", Context.MODE_PRIVATE)

    fun read(context: Context) = runCatching {
        Json.decodeFromString(MediaOptions.serializer(),prefs(context).getString(KEY,null) ?: "{}")
    }.getOrDefault(MediaOptions())

    fun save(context: Context, options: MediaOptions) {
        prefs(context).edit().putString(KEY,Json.encodeToString(MediaOptions.serializer(),options)).apply()
    }

    fun show(activity: Activity) {
        val p = read(activity)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (resources.displayMetrics.density*16).toInt()
            setPadding(pad,pad,pad,pad)
        }
        fun option(label: Int, enabled: Boolean) = CheckBox(activity).apply {
            setText(label)
            isChecked = enabled
            body.addView(this)
        }
        fun language(label: Int, value: String): EditText {
            body.addView(TextView(activity).apply { setText(label) })
            return EditText(activity).apply {
                setText(value)
                isSingleLine = true
                filters = arrayOf(android.text.InputFilter.LengthFilter(128))
                body.addView(this)
            }
        }
        body.addView(TextView(activity).apply { setText(R.string.media_language_help) })
        val auto = option(R.string.media_auto,p.automatic)
        val first = language(R.string.media_primary,p.primary)
        val second = language(R.string.media_secondary,p.secondary)
        val others = language(R.string.media_other,p.others)
        val all = option(R.string.media_all,p.keepAll)
        val quality = option(R.string.media_quality,p.preserveAudio)
        val dub = option(R.string.media_dub,p.preferDub)
        val strict = option(R.string.media_strict,p.strict)
        val skip = option(R.string.media_skip,p.skip)
        val unknown = option(R.string.media_unknown,p.pauseUnknown)
        val manual = option(R.string.media_manual,p.manual)
        val profiles = Spinner(activity).apply {
            adapter = ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,
                listOf(activity.getString(R.string.media_max),activity.getString(R.string.media_profile)))
            setSelection(if (p.original) 1 else 0)
            body.addView(this)
        }
        val video = option(R.string.media_telegram,p.processVideo)
        val file = option(R.string.media_file,p.processDocument)
        val local = option(R.string.media_local,p.local)
        val subs = option(R.string.media_text,p.textSubs)
        val hardware = option(R.string.media_hardware,p.hardware)
        val software = option(R.string.media_software,p.software)
        val charging = option(R.string.media_charge,p.charging)
        val parallel = option(R.string.media_parallel,p.parallel)
        body.addView(Button(activity).apply {
            setText(R.string.media_reset)
            setOnClickListener {
                first.setText("hin")
                second.setText("eng")
                others.setText("")
                listOf(auto,all,quality,dub).forEach { it.isChecked = true }
                listOf(strict,skip,unknown,manual).forEach { it.isChecked = false }
            }
        })
        AlertDialog.Builder(activity,R.style.AlertDialogCustom).setTitle(R.string.media_title)
            .setView(ScrollView(activity).apply { addView(body) })
            .setNegativeButton(R.string.cancel,null)
            .setPositiveButton(android.R.string.ok) { _,_ ->
                save(activity,MediaOptions(automatic = auto.isChecked, primary = first.text.toString(),
                    secondary = second.text.toString(), others = others.text.toString(), keepAll = all.isChecked,
                    preserveAudio = quality.isChecked, preferDub = dub.isChecked, strict = strict.isChecked,
                    skip = skip.isChecked, pauseUnknown = unknown.isChecked, manual = manual.isChecked,
                    original = profiles.selectedItemPosition == 1, processVideo = video.isChecked,
                    processDocument = file.isChecked, local = local.isChecked, textSubs = subs.isChecked,
                    hardware = hardware.isChecked, software = software.isChecked, charging = charging.isChecked, parallel = parallel.isChecked))
            }.show()
    }

    fun reason(problem: Problem) = when (problem) {
        Problem.HINDI -> R.string.media_problem_hindi
        Problem.CHOOSE -> R.string.media_choose
        Problem.SUBTITLES -> R.string.media_problem_subs
        Problem.VIDEO -> R.string.media_problem_video
        Problem.HDR -> R.string.media_problem_hdr
        Problem.SPACE -> R.string.media_problem_space
        Problem.DISABLED -> R.string.media_problem_disabled
        Problem.POWER -> R.string.media_problem_power
        Problem.STREAMS -> R.string.media_problem_streams
        Problem.INVALID -> R.string.tg_format_error
    }
}
