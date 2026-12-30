package com.tiredvpn.android.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tiredvpn.android.R
import com.tiredvpn.android.databinding.ActivityServerLocationsBinding
import com.tiredvpn.android.importer.ConfigCodec
import com.tiredvpn.android.importer.ImportPreview
import com.tiredvpn.android.vpn.ServerPoolConfig
import com.tiredvpn.android.vpn.ServerRepository
import com.tiredvpn.android.vpn.VpnConfig

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.tiredvpn.android.util.PingManager
import com.tiredvpn.android.util.StoreWriteError

class ServerListActivity : BaseActivity() {
    private lateinit var binding: ActivityServerLocationsBinding
    private lateinit var adapter: ServerAdapter

    /** The ping wave started by the last refresh; superseded by the next one. */
    internal var pingJob: Job? = null

    /** How a single row is measured. A seam, so tests never open a socket. */
    internal var latencyProbe: suspend (VpnConfig) -> Long = { server ->
        PingManager.ping(server.serverAddress, server.serverPort)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityServerLocationsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupWindowInsets(binding.root)

        setupRecyclerView()
        setupListeners()

        // Hide elements we aren't using yet
        binding.fastestServerCard.visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun setupRecyclerView() {
        adapter = ServerAdapter(
            emptyList(),
            null,
            lifecycleScope, // Pass lifecycleScope
            onServerClick = { server ->
                // Leaving the screen on a refused write is what made the choice
                // look taken: Main reads the pointer back and shows the server
                // that is still active.
                if (StoreWriteError.unless(
                        ServerRepository.setActiveServerId(this, server.id),
                        this,
                        R.string.store_active_failed,
                    )
                ) {
                    refreshList()
                    finish() // Go back to Main
                }
            },
            onServerLongClick = { server ->
                showServerOptions(server)
            }
        )
        binding.serverList.layoutManager = LinearLayoutManager(this)
        binding.serverList.adapter = adapter
    }

    private fun setupListeners() {
        binding.backButton.setOnClickListener { finish() }
        binding.addServerButton.setOnClickListener {
            // Check clipboard for server config
            checkClipboardAndAdd()
        }
    }

    /**
     * The add button offers the clipboard only when the clipboard actually holds
     * something importable - which is decided by parsing it, not by looking for
     * a substring. The previous heuristic ("contains serverAddress") missed
     * every link list and every base64 subscription.
     */
    private fun checkClipboardAndAdd() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipData = clipboard.primaryClip

        if (clipData != null && clipData.itemCount > 0) {
            val clipText = (0 until clipData.itemCount)
                .joinToString("\n") { clipData.getItemAt(it).coerceToText(this).toString() }

            val parsed = ConfigCodec.parse(clipText)
            if (parsed.servers.isNotEmpty()) {
                ImportPreview.show(this, parsed, fromExternalSource = false) { refreshList() }
                return
            }
        }

        // Nothing importable in the clipboard, open manual add
        openServerConfig()
    }

    private fun openServerConfig() {
        val intent = Intent(this, ServerConfigActivity::class.java)
        startActivity(intent)
    }

    private fun refreshList() {
        repaintList()

        // Ping servers in background
        pingServers(ServerRepository.getServers(this))
    }

    /** Redraw the rows from whatever is stored right now. */
    private fun repaintList() {
        val servers = ServerRepository.getServers(this)
        val activeServer = ServerRepository.getActiveServer(this)
        val pool = poolIdsFor(servers, activeServer)
        binding.allLocationsHeader.text = if (pool.size > 1) {
            getString(R.string.pool_title, pool.size) + "\n" + getString(R.string.pool_help)
        } else getString(R.string.all_locations)
        adapter.updateList(servers, activeServer?.id, pool)
    }

    /** Ids of the servers the core may fail over between, active one included. */
    private fun poolIdsFor(servers: List<VpnConfig>, active: VpnConfig?): Set<String> {
        if (active == null) return emptySet()
        return ServerPoolConfig.selectPool(servers, active).map { it.id }.toSet()
    }
    
    /**
     * One ping per server, all at once, at most one wave at a time.
     *
     * A ping runs up to ~3 seconds, and this screen refreshes on every resume
     * and after every edit - so without the cancel below, several waves would
     * be in the air at once, each describing a list that no longer exists. The
     * cancelled wave never reaches its write: the store is touched only after
     * the suspension point.
     */
    private fun pingServers(servers: List<VpnConfig>) {
        pingJob?.cancel()
        pingJob = lifecycleScope.launch {
            servers.forEach { server ->
                // Launch individual coroutine for each server to ping in parallel
                launch {
                    val latency = latencyProbe(server)

                    // updateLatency and not a read-then-save pair: the captured
                    // `server` is a whole record from up to three seconds ago,
                    // and re-reading it here narrows the window without closing
                    // it — getServer and saveServer take the repository's lock
                    // separately, so a delete or an edit can still land between
                    // them. updateLatency exists to do the whole read, check
                    // and write inside one critical section, and is the only
                    // caller-visible way to write a latency without rewriting
                    // the record around it.
                    ServerRepository.updateLatency(this@ServerListActivity, server.id, latency)

                    // Already on the main dispatcher here (lifecycleScope).
                    repaintList()
                }
            }
        }
    }

    private fun showServerOptions(server: VpnConfig) {
        val options = arrayOf("Share", "Copy link", "Edit", "Delete")
        MaterialAlertDialogBuilder(this)
            .setTitle(server.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> shareServer(server)
                    1 -> copyServerLink(server)
                    2 -> editServer(server)
                    3 -> deleteServer(server)
                }
            }
            .show()
    }

    private fun shareServer(server: VpnConfig) {
        val link = server.toUrl()
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "TiredVPN: ${server.name}")
            putExtra(Intent.EXTRA_TEXT, link)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.share_server)))
    }

    private fun copyServerLink(server: VpnConfig) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText("TiredVPN config", server.toUrl())
        )
        Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show()
    }

    private fun editServer(server: VpnConfig) {
        val intent = Intent(this, ServerConfigActivity::class.java)
        intent.putExtra("SERVER_ID", server.id)
        startActivity(intent)
    }

    private fun deleteServer(server: VpnConfig) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Server")
            .setMessage("Are you sure you want to delete ${server.name}?")
            .setPositiveButton("Delete") { _, _ ->
                // refreshList still runs on a refusal: the row is redrawn from
                // storage, so the server the user tried to delete reappears.
                // That plus the toast is the honest picture; silently redrawing
                // it with no explanation was the defect.
                StoreWriteError.unless(
                    ServerRepository.deleteServer(this, server.id),
                    this,
                    R.string.store_delete_failed,
                )
                refreshList()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
