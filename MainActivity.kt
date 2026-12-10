package com.strongvpn.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var backend: GoBackend
    private lateinit var serverManager: ServerManager

    private lateinit var tvStatus: TextView
    private lateinit var tvTimer: TextView
    private lateinit var tvPowerIcon: TextView
    private lateinit var tvConnectLabel: TextView
    private lateinit var tvRxBytes: TextView
    private lateinit var tvTxBytes: TextView
    private lateinit var tvServerEndpoint: TextView
    private lateinit var spinnerServers: Spinner
    private lateinit var btnConnectContainer: FrameLayout

    private var servers = mutableListOf<VpnServer>()
    private var selectedServer: VpnServer? = null
    private var isConnected = false
    private var isBusy = false
    private var connectedStartTime = 0L
    private var monitorJob: Job? = null

    private val vpnTunnel = object : Tunnel {
        override fun getName(): String = "StrongVpnTunnel"
        override fun onStateChange(newState: Tunnel.State) {
            runOnUiThread {
                isConnected = (newState == Tunnel.State.UP)
                if (isConnected) {
                    connectedStartTime = System.currentTimeMillis()
                    startStatsMonitor()
                } else {
                    stopStatsMonitor()
                }
                updateConnectionUI()
            }
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            toggleVpn()
        } else {
            Toast.makeText(this, "يجب منح إذن الـ VPN لبدء الاتصال", Toast.LENGTH_SHORT).show()
        }
    }

    private val importConfLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { handleImportedConfigFile(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        backend = GoBackend(applicationContext)
        serverManager = ServerManager(this)

        initViews()
        requestNotificationPermissionIfNeeded()
        loadServersIntoSpinner()
    }

    private fun initViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvTimer = findViewById(R.id.tvTimer)
        tvPowerIcon = findViewById(R.id.tvPowerIcon)
        tvConnectLabel = findViewById(R.id.tvConnectLabel)
        tvRxBytes = findViewById(R.id.tvRxBytes)
        tvTxBytes = findViewById(R.id.tvTxBytes)
        tvServerEndpoint = findViewById(R.id.tvServerEndpoint)
        spinnerServers = findViewById(R.id.spinnerServers)
        btnConnectContainer = findViewById(R.id.btnConnectContainer)

        btnConnectContainer.setOnClickListener {
            if (!isBusy) checkPermissionAndConnect()
        }

        findViewById<MaterialButton>(R.id.btnAddServer).setOnClickListener {
            showAddServerDialog()
        }

        findViewById<MaterialButton>(R.id.btnImportFile).setOnClickListener {
            importConfLauncher.launch("*/*")
        }

        findViewById<MaterialButton>(R.id.btnKillSwitch).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "افتح إعدادات الشبكة -> VPN لتفعيل الحظر الدائم", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<MaterialButton>(R.id.btnDeleteServer).setOnClickListener {
            val current = selectedServer ?: return@setOnClickListener
            if (isConnected) {
                Toast.makeText(this, "اقطع الاتصال أولاً قبل حذف الخادم", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            serverManager.deleteServer(current.id)
            loadServersIntoSpinner()
            Toast.makeText(this, "تم حذف الخادم", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun loadServersIntoSpinner() {
        servers = serverManager.getServers()
        val displayNames = if (servers.isEmpty()) {
            listOf("لا يوجد خادم — اضغط (+ إضافة خادم)")
        } else {
            servers.map { it.name }
        }

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, displayNames).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerServers.adapter = adapter

        spinnerServers.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                (view as? TextView)?.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                if (servers.isNotEmpty() && position in servers.indices) {
                    selectedServer = servers[position]
                    tvServerEndpoint.text = "Endpoint: ${selectedServer?.extractEndpoint()}"
                } else {
                    selectedServer = null
                    tvServerEndpoint.text = "Endpoint: -"
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun showAddServerDialog(prefillName: String = "", prefillConfig: String = "") {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_add_server, null)
        val etName = dialogView.findViewById<EditText>(R.id.etServerName)
        val etConfig = dialogView.findViewById<EditText>(R.id.etRawConfig)
        val etExcluded = dialogView.findViewById<EditText>(R.id.etExcludedApps)

        etName.setText(prefillName)
        etConfig.setText(prefillConfig)

        AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("حفظ الخادم") { _, _ ->
                val name = etName.text.toString().trim().ifEmpty { "خادمي الخاص" }
                val raw = etConfig.text.toString().trim()
                val excluded = etExcluded.text.toString().trim()

                if (raw.isEmpty()) {
                    Toast.makeText(this, "يرجى لصق إعدادات WireGuard أولاً", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                try {
                    val testServer = VpnServer(UUID.randomUUID().toString(), name, raw, excluded)
                    // Validate config syntax immediately
                    Config.parse(ByteArrayInputStream(testServer.buildFinalConfig().toByteArray(StandardCharsets.UTF_8)))
                    serverManager.addServer(testServer)
                    loadServersIntoSpinner()
                    spinnerServers.setSelection(servers.size - 1)
                    Toast.makeText(this, "تم حفظ الخادم بنجاح ✓", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "صيغة الإعدادات غير صحيحة: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun handleImportedConfigFile(uri: Uri) {
        try {
            val inputStream = contentResolver.openInputStream(uri) ?: return
            val content = BufferedReader(InputStreamReader(inputStream)).use { it.readText() }
            val fileName = uri.lastPathSegment?.substringAfterLast("/")?.removeSuffix(".conf") ?: "خادم مستورد"
            showAddServerDialog(prefillName = fileName, prefillConfig = content)
        } catch (e: Exception) {
            Toast.makeText(this, "فشل قراءة الملف: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun checkPermissionAndConnect() {
        if (!isConnected && selectedServer == null) {
            Toast.makeText(this, "أضف خادماً أو استورد ملف .conf أولاً", Toast.LENGTH_SHORT).show()
            showAddServerDialog()
            return
        }

        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            toggleVpn()
        }
    }

    private fun toggleVpn() {
        isBusy = true
        if (!isConnected) {
            tvStatus.text = getString(R.string.status_connecting)
        }

        val targetServer = selectedServer
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (!isConnected && targetServer != null) {
                    val configBytes = targetServer.buildFinalConfig().toByteArray(StandardCharsets.UTF_8)
                    val config = Config.parse(ByteArrayInputStream(configBytes))
                    backend.setState(vpnTunnel, Tunnel.State.UP, config)
                } else {
                    backend.setState(vpnTunnel, Tunnel.State.DOWN, null)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = getString(R.string.status_disconnected)
                    Toast.makeText(this@MainActivity, "خطأ في الاتصال: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isBusy = false
                }
            }
        }
    }

    private fun updateConnectionUI() {
        val ringDrawable = btnConnectContainer.background as? GradientDrawable
        if (isConnected) {
            tvStatus.text = getString(R.string.status_connected)
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            tvConnectLabel.text = getString(R.string.disconnect)
            tvPowerIcon.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            ringDrawable?.setStroke(10, ContextCompat.getColor(this, R.color.accent_green))
            spinnerServers.isEnabled = false
        } else {
            tvStatus.text = getString(R.string.status_disconnected)
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            tvConnectLabel.text = getString(R.string.connect)
            tvPowerIcon.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            ringDrawable?.setStroke(10, ContextCompat.getColor(this, R.color.accent_cyan))
            tvTimer.text = "00:00:00"
            tvRxBytes.text = "0.00 MB"
            tvTxBytes.text = "0.00 MB"
            spinnerServers.isEnabled = true
        }
    }

    private fun startStatsMonitor() {
        monitorJob?.cancel()
        monitorJob = lifecycleScope.launch {
            while (isActive && isConnected) {
                val elapsedSec = (System.currentTimeMillis() - connectedStartTime) / 1000
                val hours = elapsedSec / 3600
                val minutes = (elapsedSec % 3600) / 60
                val seconds = elapsedSec % 60
                tvTimer.text = String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)

                try {
                    val stats = withContext(Dispatchers.IO) { backend.getStatistics(vpnTunnel) }
                    tvRxBytes.text = formatBytes(stats.totalRx())
                    tvTxBytes.text = formatBytes(stats.totalTx())
                } catch (_: Exception) {
                }

                delay(1000)
            }
        }
    }

    private fun stopStatsMonitor() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private fun formatBytes(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
            else -> String.format(Locale.US, "%.1f KB", kb)
        }
    }

    override fun onDestroy() {
        stopStatsMonitor()
        super.onDestroy()
    }
}
