package com.sahl.tools

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast

/**
 * Map Link Converter.
 * Share any `share.google/...`, Google Maps, Waze, Apple Maps, OSM, or `geo:` link
 * (or paste a link / coordinates / place name) to generate links for Google Maps,
 * Waze, Organic Maps, OsmAnd, Apple Maps, OpenStreetMap, HERE WeGo, Yandex Maps,
 * and universal `geo:` URIs.
 */
class MapLinkActivity : Activity() {
    private lateinit var box: EditText
    private lateinit var results: LinearLayout
    private var convertToken = 0

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val input = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getStringExtra("url")
            ?: intent.dataString
            ?: ""

        val col = sahlScreen(getString(R.string.map_t))
        box = EditText(this).apply {
            hint = getString(R.string.map_hint)
            typeface = sahlFont()
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(getColor(R.color.text))
            setText(input)
        }
        col.addSpaced(card().apply {
            addView(box, LinearLayout.LayoutParams(-1, -2))
            addView(row(
                sahlButton(getString(R.string.paste_link)) {
                    val clip = getSystemService(ClipboardManager::class.java).primaryClip
                    val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MapLinkActivity)?.toString() ?: ""
                    if (t.isNotBlank()) {
                        box.setText(t)
                        convert()
                    }
                },
                sahlButton(getString(R.string.map_convert)) { convert() },
                sahlButton(getString(R.string.clear)) {
                    convertToken++
                    box.setText("")
                    results.removeAllViews()
                }
            ))
        })
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(results)
        if (input.isNotBlank()) convert()
    }

    private fun convert() {
        val raw = box.text.toString().trim()
        results.removeAllViews()
        if (raw.isEmpty()) {
            results.addView(label(getString(R.string.map_empty), 15f, R.color.sub))
            return
        }

        val token = ++convertToken
        val url = MapLinkConverter.extractUrl(raw)
        if (url != null && url.startsWith("http", ignoreCase = true)) {
            val statusCard = card()
            statusCard.addView(label("⏳  " + getString(R.string.map_resolving), 15f, R.color.emerald, true))
            results.addSpaced(statusCard)
            Thread {
                val hops = try { MapLinkResolver.resolveRedirects(url) } catch (_: Throwable) { listOf(url) }
                val resolved = hops.lastOrNull() ?: url
                val parsed = MapLinkConverter.parse(raw, resolved)
                runOnUiThread {
                    if (token != convertToken || isFinishing || isDestroyed) return@runOnUiThread
                    results.removeAllViews()
                    if (parsed == null) {
                        results.addSpaced(card().apply {
                            addView(label(getString(R.string.map_no_location), 15f, R.color.text, true))
                            addView(label(resolved, 13f, R.color.sub).apply {
                                setPadding(0, dp(4), 0, dp(6))
                                setTextIsSelectable(true)
                            })
                            addView(row(
                                sahlButton(getString(R.string.open)) { LinkActivity.openInBrowser(this@MapLinkActivity, resolved) },
                                sahlButton(getString(R.string.copy)) { copy(resolved) }
                            ))
                        })
                    } else {
                        renderLocation(
                            parsed,
                            hops,
                            token,
                            autoLookup = !parsed.hasCoords && !parsed.query.isNullOrBlank()
                        )
                    }
                }
            }.start()
        } else {
            val parsed = MapLinkConverter.parse(raw)
            if (parsed == null) {
                results.addView(label(getString(R.string.map_no_location), 15f, R.color.sub))
            } else {
                renderLocation(
                    parsed,
                    emptyList(),
                    token,
                    autoLookup = !parsed.hasCoords && !parsed.query.isNullOrBlank()
                )
            }
        }
    }

    private fun renderLocation(
        loc: MapLinkConverter.MapLocation,
        hops: List<String>,
        token: Int,
        autoLookup: Boolean = false,
        lookupFailed: Boolean = false,
        candidates: List<MapLinkResolver.GeocodedPlace> = emptyList()
    ) {
        results.removeAllViews()
        val links = MapLinkConverter.generateLinks(loc)

        // Summary card
        results.addSpaced(card().apply {
            addView(label("📍  " + loc.displayLabel, 18f, R.color.emerald, true).apply {
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                setTextIsSelectable(true)
            })
            if (loc.hasCoords) {
                addView(label(loc.coordsText ?: "", 14f, R.color.text).apply {
                    setPadding(0, dp(4), 0, 0)
                    setTextIsSelectable(true)
                })
                val matched = loc.matchedAddress?.takeIf { it.isNotBlank() && !it.equals(loc.query, ignoreCase = true) }
                if (matched != null) {
                    addView(label(matched, 12.5f, R.color.sub).apply {
                        textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                        setPadding(0, dp(2), 0, 0)
                        setTextIsSelectable(true)
                    })
                }
                if (loc.coordsEstimated) {
                    val controls = ArrayList<View>()
                    if (candidates.size > 1) {
                        controls.add(sahlButton(getString(R.string.map_change_match)) {
                            showMatchPicker(loc, hops, token, candidates)
                        })
                    }
                    controls.add(sahlButton(getString(R.string.map_use_name_only)) {
                        val nameOnly = loc.copy(lat = null, lng = null, matchedAddress = null, coordsEstimated = false)
                        renderLocation(nameOnly, hops, token, autoLookup = false, lookupFailed = false, candidates = candidates)
                    })
                    addView(row(*controls.toTypedArray()))
                }
            } else if (autoLookup && !loc.query.isNullOrBlank()) {
                addView(label("⏳  " + getString(R.string.map_finding_coords), 13.5f, R.color.sub).apply {
                    setPadding(0, dp(4), 0, 0)
                })
                lookupCoordsAsync(loc, hops, token)
            } else {
                val msg = if (lookupFailed) getString(R.string.map_coords_not_found) else getString(R.string.map_query_only)
                addView(label(msg, 13.5f, R.color.sub).apply {
                    setPadding(0, dp(4), 0, 0)
                })
                val query = loc.query
                if (!query.isNullOrBlank()) {
                    val findBtn = sahlButton("🔎  " + getString(R.string.map_find_coords)) {}
                    findBtn.setOnClickListener {
                        findBtn.isEnabled = false
                        findBtn.text = "⏳  " + getString(R.string.map_finding_coords)
                        lookupCoordsAsync(loc, hops, token)
                    }
                    addView(findBtn)
                }
            }

            if (hops.size > 1) {
                val hopHosts = hops.mapNotNull { Uri.parse(it).host?.removePrefix("www.") }.distinct()
                if (hopHosts.size > 1) {
                    addView(label("↪  " + hopHosts.joinToString(" → "), 12.5f, R.color.sub).apply {
                        setPadding(0, dp(4), 0, 0)
                    })
                }
            }

            val allText = MapLinkConverter.formatShareAll(loc, links)
            addView(row(
                sahlButton(getString(R.string.map_share_all)) { shareText(allText) },
                sahlButton(getString(R.string.map_copy_all)) { copy(allText) },
                if (loc.hasCoords) sahlButton(getString(R.string.map_copy_coords)) { copy(loc.coordsText ?: "") } else View(this@MapLinkActivity)
            ))
        })

        // Sort installed map apps first
        val installedInfo = links.associate { link ->
            link.app to findInstalledPackage(link.app)
        }
        val sortedLinks = links.sortedByDescending { installedInfo[it.app] != null }

        for (link in sortedLinks) {
            val pkg = installedInfo[link.app]
            results.addSpaced(mapAppCard(link, pkg))
        }
    }

    private fun showMatchPicker(
        loc: MapLinkConverter.MapLocation,
        hops: List<String>,
        token: Int,
        candidates: List<MapLinkResolver.GeocodedPlace>
    ) {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialogRef: android.app.AlertDialog? = null
        for (c in candidates) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
                addView(label(c.displayName, 14.5f, R.color.text, true).apply {
                    textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                })
                addView(label("${c.lat}, ${c.lng}", 12.5f, R.color.sub).apply {
                    setPadding(0, dp(2), 0, 0)
                })
                setOnClickListener {
                    dialogRef?.dismiss()
                    val updated = loc.copy(
                        lat = c.lat,
                        lng = c.lng,
                        query = loc.query ?: c.displayName,
                        matchedAddress = c.displayName,
                        coordsEstimated = true
                    )
                    renderLocation(updated, hops, token, autoLookup = false, lookupFailed = false, candidates = candidates)
                }
            }
            list.addView(item)
        }
        dialogRef = sahlDialog(
            getString(R.string.map_choose_match),
            list,
            getString(R.string.map_use_name_only) to { d ->
                d.dismiss()
                val nameOnly = loc.copy(lat = null, lng = null, matchedAddress = null, coordsEstimated = false)
                renderLocation(nameOnly, hops, token, autoLookup = false, lookupFailed = false, candidates = candidates)
            }
        )
    }

    private fun lookupCoordsAsync(loc: MapLinkConverter.MapLocation, hops: List<String>, token: Int) {
        val query = loc.query?.takeIf { it.isNotBlank() } ?: return
        Thread {
            val candidates = MapLinkResolver.geocodePlaces(applicationContext, query, loc.countryHint)
            runOnUiThread {
                if (token != convertToken || isFinishing || isDestroyed) return@runOnUiThread
                val first = candidates.firstOrNull()
                if (first == null) {
                    renderLocation(loc, hops, token, autoLookup = false, lookupFailed = true)
                } else {
                    val updated = loc.copy(
                        lat = first.lat,
                        lng = first.lng,
                        query = loc.query ?: first.displayName,
                        matchedAddress = first.displayName,
                        coordsEstimated = true
                    )
                    renderLocation(updated, hops, token, autoLookup = false, lookupFailed = false, candidates = candidates)
                }
            }
        }.start()
    }

    private fun mapAppCard(link: MapLinkConverter.MapLink, installedPkg: String?) = card().apply {
        val header = LinearLayout(this@MapLinkActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        if (installedPkg != null) {
            val iconDrawable: Drawable? = try { packageManager.getApplicationIcon(installedPkg) } catch (_: Exception) { null }
            if (iconDrawable != null) {
                header.addView(ImageView(this@MapLinkActivity).apply {
                    setImageDrawable(iconDrawable)
                }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) })
            }
        }
        header.addView(label(link.app.displayName, 17f, R.color.text, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (installedPkg != null) {
            header.addView(label(getString(R.string.map_installed), 12f, R.color.card, true).apply {
                background = rounded(R.color.emerald, 10)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            })
        }
        addView(header)

        addView(label(MapLinkConverter.formatDisplayUrl(link.url), 13f, R.color.sub).apply {
            setPadding(0, dp(6), 0, dp(4))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextIsSelectable(true)
        })

        addView(row(
            sahlButton(getString(R.string.open)) { openMapLink(link, installedPkg) },
            sahlButton(getString(R.string.copy)) { copy(link.url) },
            sahlButton(getString(R.string.share)) { shareText(link.url) }
        ))
    }

    private fun findInstalledPackage(app: MapLinkConverter.MapApp): String? {
        for (pkg in app.packages) {
            val installed = try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
            if (installed) return pkg
        }
        return null
    }

    private fun openMapLink(link: MapLinkConverter.MapLink, installedPkg: String?) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link.openUri))
            if (installedPkg != null) {
                intent.setPackage(installedPkg)
            }
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
            if (installedPkg != null) {
                // Retry without explicit package in case the app handles a different URI form
                val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(link.url))
                if (fallback.resolveActivity(packageManager) != null) {
                    startActivity(fallback)
                    return
                }
            }
            if (link.url.startsWith("http", ignoreCase = true)) {
                LinkActivity.openInBrowser(this, link.url)
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url)))
            }
        } catch (_: Exception) {
            Toast.makeText(this, R.string.map_open_fail, Toast.LENGTH_SHORT).show()
        }
    }
}
