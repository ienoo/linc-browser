package com.doing.browser

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.doing.browser.databinding.ActivityHistoryBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private lateinit var adapter: HistoryAdapter

    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)
    private val monthDayFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.CHINA)
    private val fullDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.CHINA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = HistoryAdapter()
        binding.historyList.adapter = adapter
        binding.historyList.setOnItemClickListener { _, _, position, _ ->
            openEntry(adapter.getItem(position))
        }
        binding.historyList.setOnItemLongClickListener { _, _, position, _ ->
            confirmDelete(adapter.getItem(position))
            true
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_clear -> {
                    confirmClear()
                    true
                }
                else -> false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHistory()
    }

    private fun refreshHistory() {
        val entries = HistoryStore.load(this)
        adapter.submit(entries)

        val empty = entries.isEmpty()
        binding.historyList.visibility = if (empty) View.GONE else View.VISIBLE
        binding.emptyGroup.visibility = if (empty) View.VISIBLE else View.GONE
        binding.summary.text = if (empty) {
            getString(R.string.history_summary_empty)
        } else {
            getString(R.string.history_summary, entries.size)
        }
        binding.toolbar.menu.findItem(R.id.action_clear)?.isEnabled = !empty
    }

    private fun openEntry(entry: HistoryEntry) {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.parse(entry.url)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
        finish()
    }

    private fun confirmDelete(entry: HistoryEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.history_delete_title)
            .setMessage(entry.url)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                if (HistoryStore.delete(this, entry.id)) {
                    refreshHistory()
                    toast(R.string.history_deleted)
                } else {
                    toast(R.string.history_delete_failed)
                }
            }
            .show()
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.history_clear_title)
            .setMessage(R.string.history_clear_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.history_clear) { _, _ ->
                if (HistoryStore.clear(this)) {
                    refreshHistory()
                    toast(R.string.history_cleared)
                } else {
                    toast(R.string.history_clear_failed)
                }
            }
            .show()
    }

    private fun formatVisited(timestamp: Long): String {
        val zoned = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())
        val date = zoned.toLocalDate()
        val today = LocalDate.now()
        val time = zoned.format(timeFormatter)
        return when {
            date == today -> getString(R.string.history_today, time)
            date == today.minusDays(1) -> getString(R.string.history_yesterday, time)
            date.year == today.year -> zoned.format(monthDayFormatter)
            else -> zoned.format(fullDateFormatter)
        }
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    private inner class HistoryAdapter : BaseAdapter() {

        private val items = mutableListOf<HistoryEntry>()

        fun submit(entries: List<HistoryEntry>) {
            items.clear()
            items.addAll(entries)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): HistoryEntry = items[position]

        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View
            val holder: RowHolder
            if (convertView == null) {
                view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_history, parent, false)
                holder = RowHolder(
                    title = view.findViewById(R.id.itemTitle),
                    url = view.findViewById(R.id.itemUrl),
                    time = view.findViewById(R.id.itemTime)
                )
                view.tag = holder
            } else {
                view = convertView
                holder = view.tag as RowHolder
            }

            val entry = getItem(position)
            holder.title.text = entry.title
            holder.url.text = entry.url
            holder.time.text = formatVisited(entry.visitedAt)
            return view
        }
    }

    private data class RowHolder(
        val title: TextView,
        val url: TextView,
        val time: TextView
    )
}
