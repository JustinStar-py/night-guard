package ir.night.guard

import android.view.*
import android.widget.*

fun MainActivity.appPicker(initial: Set<String>, done: (Set<String>) -> Unit) {
    val selected = initial.toMutableSet()
    val search = field("جست‌وجوی برنامه", "")
    val filters = row()
    val list = ListView(this)
    val panel = column().apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setBackgroundColor(palette.surface)
        addView(search)
        addView(filters)
        addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    val dialog = dialog().setTitle("انتخاب برنامه‌ها").setView(panel)
        .setPositiveButton("تأیید") { _, _ -> done(selected.toSet()) }
        .setNegativeButton("انصراف", null).show()
    dialog.window?.setLayout(-1, -1)
    var all = emptyList<AppEntry>()
    var visible = all
    var filter = 0
    val rows = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = getItem(position)
            val check = convertView as? CheckBox ?: CheckBox(this@appPicker).apply {
                minimumHeight = dp(56)
                textSize = 16f
                setTextColor(palette.ink)
                compoundDrawablePadding = dp(10)
            }
            check.text = item.label
            check.isChecked = item.packageName in selected
            val icon = runCatching { packageManager.getApplicationIcon(item.packageName) }.getOrNull()
            icon?.setBounds(0, 0, dp(32), dp(32))
            check.setCompoundDrawablesRelative(null, null, icon, null)
            check.setOnClickListener {
                if (check.isChecked) selected.add(item.packageName) else selected.remove(item.packageName)
                if (filter == 1) visible = visible.filter { it.packageName in selected }
                notifyDataSetChanged()
                dialog.setTitle("انتخاب برنامه‌ها  ·  ${selected.size}".fa())
            }
            return check
        }
    }
    list.adapter = rows
    fun update() {
        val q = search.text.toString().trim()
        visible = all.filter { (filter == 0 || filter == 1 && it.packageName in selected ||
            filter == 2 && it.system) && (it.label.contains(q, true) || it.packageName.contains(q, true)) }
        rows.notifyDataSetChanged()
        dialog.setTitle("انتخاب برنامه‌ها  ·  ${selected.size}".fa())
    }
    listOf("همه", "منتخب", "سیستمی").forEachIndexed { i, title ->
        filters.flex(action(title) { filter = i; update() })
    }
    search.watch { update() }
    GuardRuntime.runPolicySafe(this, "apps") {
        val entries = controller.listUserLaunchableApps()
        val missing = initial - entries.map { it.packageName }.toSet()
        runOnUiThread {
            all = entries + missing.map { AppEntry(it, it, false) }
            update()
        }
    }
}
