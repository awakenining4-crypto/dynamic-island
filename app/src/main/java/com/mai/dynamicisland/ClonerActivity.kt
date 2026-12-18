package com.mai.dynamicisland

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.util.concurrent.atomic.AtomicBoolean

private const val C_PINK = 0xFFFF2D8A.toInt()
private const val C_PINK_DARK = 0xFFC2185B.toInt()
private const val C_PINK_SOFT = 0xFFFFE3EF.toInt()
private const val C_INK = 0xFF2B0A1C.toInt()
private const val C_MUTED = 0xFF8A5A73.toInt()

class ClonerActivity : Activity() {
    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).toInt()

    private data class AppItem(
        val label: String,
        val pkg: String,
        val icon: Drawable?,
        val info: ApplicationInfo,
        val cloneCount: Int
    )

    private lateinit var clonesContainer: LinearLayout
    private lateinit var appsContainer: LinearLayout
    private lateinit var searchBox: EditText
    private lateinit var loadingText: TextView

    private var allApps: List<AppItem> = emptyList()
    private var installedClones: List<AppItem> = emptyList()
    private var installedPkgSet: Set<String> = emptySet()

    private var activeDialog: AlertDialog? = null
    private var activeStatusText: TextView? = null
    private var activeProgressBar: ProgressBar? = null
    private var activeCloneBtn: Button? = null
    private var activeCancelFlag = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFFFFF3F8.toInt())
            fitsSystemWindows = true
            isVerticalScrollBarEnabled = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
        }
        scroll.addView(root)

        // Header with Back
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        topRow.addView(pillButton("← Back", outline = true) { finish() })
        val title = TextView(this).apply {
            text = "App Cloner"
            textSize = 24f
            setTextColor(C_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        }
        topRow.addView(title)
        root.addView(topRow)

        root.addView(TextView(this).apply {
            text = "Make 2, 3, 4 or more separate copies of any app on your phone."
            textSize = 14f
            setTextColor(C_PINK_DARK)
            setPadding(0, 0, 0, dp(10))
        })

        // Honest note card
        val noteCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(0xFFFFF0F6.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0xFFF8BBD0.toInt())
            }
        }
        noteCard.addView(TextView(this).apply {
            text = "Some apps that check their own signature (like WhatsApp or banking apps) may not log in when cloned."
            textSize = 12.5f
            setTextColor(C_MUTED)
        })
        root.addView(noteCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // My Clones section
        clonesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card(root, "My Clones") { c -> c.addView(clonesContainer) }

        // Installed Apps section
        card(root, "Pick an app to clone") { c ->
            searchBox = EditText(this).apply {
                hint = "Search apps…"
                textSize = 14f
                setTextColor(C_INK)
                setHintTextColor(C_MUTED)
                setSingleLine(true)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = GradientDrawable().apply {
                    setColor(0xFFFFF5F9.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0xFFF5C2D7.toInt())
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        renderApps(s?.toString() ?: "")
                    }
                    override fun afterTextChanged(s: Editable?) {}
                })
            }
            c.addView(searchBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

            loadingText = TextView(this).apply {
                text = "Loading installed apps…"
                textSize = 13f
                setTextColor(C_MUTED)
            }
            c.addView(loadingText)

            appsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            c.addView(appsContainer)
        }

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        CloneInstallReceiver.listener = { status, clonePkg, msg ->
            runOnUiThread {
                activeProgressBar?.visibility = View.GONE
                activeCloneBtn?.isEnabled = true
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    activeDialog?.dismiss()
                    Toast.makeText(this, "Installed clone: $clonePkg", Toast.LENGTH_LONG).show()
                    loadApps()
                } else {
                    val reason = friendlyInstallError(status, msg)
                    activeStatusText?.text = "Install failed: $reason"
                    Toast.makeText(this, "Install failed: $reason", Toast.LENGTH_LONG).show()
                }
            }
        }
        loadApps()
    }

    override fun onPause() {
        super.onPause()
        CloneInstallReceiver.listener = null
    }

    private fun friendlyInstallError(status: Int, msg: String?): String = when (status) {
        PackageInstaller.STATUS_FAILURE_ABORTED -> "Cancelled."
        PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free storage on the phone."
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "Conflicts with an existing app (${msg ?: "conflict"})."
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This app is not compatible with cloning on this phone."
        else -> msg?.take(140) ?: "Unknown error ($status)"
    }

    private fun loadApps() {
        loadingText.visibility = View.VISIBLE
        Thread {
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }

            val allInstalled = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0)).map { it.packageName }.toSet()
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledPackages(0).map { it.packageName }.toSet()
                }
            } catch (_: Exception) {
                resolved.map { it.activityInfo.packageName }.toSet()
            }

            val recorded = ApkCloner.recordedClones(this)
            val seen = HashSet<String>()
            val normalApps = ArrayList<AppItem>()
            val clones = ArrayList<AppItem>()

            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!seen.add(pkg)) continue
                val appInfo = try {
                    pm.getApplicationInfo(pkg, 0)
                } catch (_: Exception) {
                    continue
                }
                val label = try {
                    pm.getApplicationLabel(appInfo).toString()
                } catch (_: Exception) {
                    pkg
                }
                val icon = try {
                    pm.getApplicationIcon(appInfo)
                } catch (_: Exception) {
                    null
                }
                if (ApkCloner.isClonePackage(pkg) || pkg in recorded) {
                    clones.add(AppItem(label, pkg, icon, appInfo, 0))
                } else if (pkg != packageName) {
                    val count = ApkCloner.countClonesOf(pkg, allInstalled)
                    normalApps.add(AppItem(label, pkg, icon, appInfo, count))
                }
            }

            normalApps.sortBy { it.label.lowercase() }
            clones.sortBy { it.label.lowercase() }

            runOnUiThread {
                installedPkgSet = allInstalled
                allApps = normalApps
                installedClones = clones
                loadingText.visibility = View.GONE
                renderClones()
                renderApps(searchBox.text?.toString() ?: "")
            }
        }.start()
    }

    private fun renderClones() {
        clonesContainer.removeAllViews()
        if (installedClones.isEmpty()) {
            clonesContainer.addView(TextView(this).apply {
                text = "No cloned apps installed yet. Tap any app below to create Clone 2, Clone 3, and more."
                textSize = 13f
                setTextColor(C_MUTED)
            })
            return
        }
        for (item in installedClones) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val iv = ImageView(this).apply {
                item.icon?.let { setImageDrawable(it) }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            row.addView(iv, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) })

            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(this).apply {
                text = item.label
                textSize = 15f
                setTextColor(C_INK)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = item.pkg
                textSize = 11.5f
                setTextColor(C_MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })

            row.addView(smallButton("Open", outline = false) {
                val launch = packageManager.getLaunchIntentForPackage(item.pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                } else {
                    Toast.makeText(this, "Could not launch ${item.label}", Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })

            row.addView(smallButton("Uninstall", outline = true) {
                val i = Intent(Intent.ACTION_DELETE, Uri.parse("package:${item.pkg}"))
                startActivity(i)
            })

            clonesContainer.addView(row)
        }
    }

    private fun renderApps(query: String) {
        appsContainer.removeAllViews()
        val q = query.trim().lowercase()
        val list = if (q.isEmpty()) allApps else allApps.filter {
            it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q)
        }
        if (list.isEmpty()) {
            appsContainer.addView(TextView(this).apply {
                text = "No matching apps found."
                textSize = 13f
                setTextColor(C_MUTED)
                setPadding(0, dp(6), 0, dp(6))
            })
            return
        }
        for (item in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(8), dp(4), dp(8))
                isClickable = true
                setOnClickListener { showCloneDialog(item) }
            }
            val iv = ImageView(this).apply {
                item.icon?.let { setImageDrawable(it) }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            row.addView(iv, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) })

            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = item.label
                textSize = 15f
                setTextColor(C_INK)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(this).apply {
                text = item.pkg
                textSize = 11.5f
                setTextColor(C_MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })

            if (item.cloneCount > 0) {
                val badge = TextView(this).apply {
                    text = if (item.cloneCount == 1) "1 clone" else "${item.cloneCount} clones"
                    textSize = 11f
                    setTextColor(C_PINK_DARK)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = GradientDrawable().apply {
                        setColor(C_PINK_SOFT)
                        cornerRadius = dp(10).toFloat()
                    }
                }
                row.addView(badge)
            } else {
                row.addView(TextView(this).apply {
                    text = "Clone ›"
                    textSize = 13f
                    setTextColor(C_PINK)
                    typeface = Typeface.DEFAULT_BOLD
                })
            }
            appsContainer.addView(row)
        }
    }

    private fun showCloneDialog(item: AppItem) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Allow app installs")
                .setMessage("Dynamic Island needs permission to install cloned apps. Turn on 'Allow from this source' and come back.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val nextNum = ApkCloner.nextFreeCloneNumber(item.pkg, installedPkgSet)
        val clonePkg = ApkCloner.clonePackageName(item.pkg, nextNum)
        val splitCount = item.info.splitPublicSourceDirs?.size ?: 0

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        box.addView(TextView(this).apply {
            text = "Copy #$nextNum  •  $clonePkg" + if (splitCount > 0) "  ($splitCount splits)" else ""
            textSize = 12.5f
            setTextColor(C_MUTED)
            setPadding(0, 0, 0, dp(10))
        })

        box.addView(TextView(this).apply {
            text = "Clone app name"
            textSize = 13f
            setTextColor(C_INK)
            typeface = Typeface.DEFAULT_BOLD
        })
        val nameInput = EditText(this).apply {
            setText("${item.label} $nextNum")
            setSelection(text.length)
            setSingleLine(true)
            textSize = 15f
        }
        box.addView(nameInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        box.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        val statusTv = TextView(this).apply {
            text = "Ready to clone."
            textSize = 13f
            setTextColor(C_MUTED)
        }
        box.addView(statusTv)

        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        activeStatusText = statusTv
        activeProgressBar = progress

        val dlg = AlertDialog.Builder(this)
            .setTitle("Clone ${item.label}")
            .setView(box)
            .setPositiveButton("Clone & Install", null)
            .setNegativeButton("Cancel") { d, _ ->
                cancelFlag.set(true)
                d.dismiss()
            }
            .create()

        dlg.setOnShowListener {
            val btn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            activeCloneBtn = btn
            btn.setOnClickListener {
                val chosenName = nameInput.text?.toString()?.trim()?.ifEmpty { "${item.label} $nextNum" } ?: "${item.label} $nextNum"
                cancelFlag.set(false)
                btn.isEnabled = false
                nameInput.isEnabled = false
                progress.visibility = View.VISIBLE
                statusTv.text = "Starting clone…"

                Thread {
                    try {
                        val res = ApkCloner.cloneInstalledApp(
                            ctx = this,
                            appInfo = item.info,
                            cloneNum = nextNum,
                            cloneLabel = chosenName,
                            cancelled = { cancelFlag.get() },
                            onProgress = { msg -> runOnUiThread { statusTv.text = msg } }
                        )
                        if (cancelFlag.get()) throw ApkCloner.CancelledException()
                        runOnUiThread { statusTv.text = "Opening Android installer…" }
                        ApkCloner.installApks(this, item.pkg, res)
                    } catch (_: ApkCloner.CancelledException) {
                        runOnUiThread {
                            progress.visibility = View.GONE
                            btn.isEnabled = true
                            nameInput.isEnabled = true
                            statusTv.text = "Cancelled."
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            progress.visibility = View.GONE
                            btn.isEnabled = true
                            nameInput.isEnabled = true
                            statusTv.text = "Error: ${e.message ?: e.javaClass.simpleName}"
                        }
                    }
                }.start()
            }
        }

        activeDialog = dlg
        dlg.show()
    }

    private fun card(parent: LinearLayout, title: String, fill: (LinearLayout) -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0xFFFAD3E5.toInt())
            }
            elevation = dp(2).toFloat()
        }
        c.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTextColor(C_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
        fill(c)
        parent.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
    }

    private fun pillButton(label: String, outline: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(if (outline) C_PINK_DARK else Color.WHITE)
        setPadding(dp(14), dp(9), dp(14), dp(9))
        val bg = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            if (outline) { setColor(Color.WHITE); setStroke(dp(1), C_PINK) } else setColor(C_PINK)
        }
        background = RippleDrawable(ColorStateList.valueOf(C_PINK_SOFT), bg, null)
        setOnClickListener { onClick() }
    }

    private fun smallButton(label: String, outline: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (outline) C_PINK_DARK else Color.WHITE)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        val bg = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (outline) { setColor(Color.WHITE); setStroke(dp(1), C_PINK) } else setColor(C_PINK)
        }
        background = RippleDrawable(ColorStateList.valueOf(C_PINK_SOFT), bg, null)
        setOnClickListener { onClick() }
    }
}
