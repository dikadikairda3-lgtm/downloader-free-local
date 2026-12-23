package com.downloaderfree.local

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.downloaderfree.local.data.DownloadStateHolder
import com.downloaderfree.local.databinding.ActivityMainBinding
import com.downloaderfree.local.ui.DownloadsFragment
import com.downloaderfree.local.ui.HomeFragment
import com.downloaderfree.local.util.MediaStoreHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var homeFragment: HomeFragment
    private lateinit var downloadsFragment: DownloadsFragment

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshDownloadBadge() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()

        if (savedInstanceState == null) {
            homeFragment = HomeFragment()
            downloadsFragment = DownloadsFragment()
            supportFragmentManager.beginTransaction()
                .add(R.id.fragmentContainer, downloadsFragment, TAG_DOWNLOADS)
                .hide(downloadsFragment)
                .add(R.id.fragmentContainer, homeFragment, TAG_HOME)
                .commit()

            DownloaderApp.triggerAutoUpdate(applicationContext)
        } else {
            homeFragment = supportFragmentManager.findFragmentByTag(TAG_HOME) as? HomeFragment
                ?: HomeFragment()
            downloadsFragment = supportFragmentManager.findFragmentByTag(TAG_DOWNLOADS) as? DownloadsFragment
                ?: DownloadsFragment()
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> {
                    supportFragmentManager.beginTransaction()
                        .hide(downloadsFragment)
                        .show(homeFragment)
                        .commit()
                    true
                }

                R.id.nav_downloads -> {
                    supportFragmentManager.beginTransaction()
                        .hide(homeFragment)
                        .show(downloadsFragment)
                        .commit()
                    downloadsFragment.refreshMedia()
                    true
                }

                else -> false
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadStateHolder.mediaVersion.collect {
                    refreshDownloadBadge()
                }
            }
        }

        requestNeededPermissions()
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshDownloadBadge()
    }

    fun refreshDownloadBadge() {
        val ctx = applicationContext
        lifecycleScope.launch {
            val total = withContext(Dispatchers.IO) {
                MediaStoreHelper.querySavedMedia(ctx, null).size
            }
            val badge = binding.bottomNav.getOrCreateBadge(R.id.nav_downloads)
            if (total > 0) {
                badge.isVisible = true
                badge.number = total
                badge.backgroundColor = ContextCompat.getColor(this@MainActivity, R.color.colorBadge)
                badge.badgeTextColor = ContextCompat.getColor(this@MainActivity, R.color.colorBadgeText)
            } else {
                badge.isVisible = false
            }
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val topInsets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = topInsets.left,
                top = topInsets.top,
                right = topInsets.right
            )
            if (Build.VERSION.SDK_INT >= 35) {
                val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
                val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
                binding.bottomNav.visibility = if (imeVisible) View.GONE else View.VISIBLE
                binding.fragmentContainer.updatePadding(bottom = if (imeVisible) imeInsets.bottom else 0)
            }
            insets
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        if (sharedText.isBlank()) return
        DownloadStateHolder.pushSharedText(sharedText)
        if (binding.bottomNav.selectedItemId != R.id.nav_home) {
            binding.bottomNav.selectedItemId = R.id.nav_home
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (!hasPermission(Manifest.permission.READ_MEDIA_VIDEO)) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
            if (!hasPermission(Manifest.permission.READ_MEDIA_IMAGES)) {
                needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        } else {
            if (!hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG_HOME = "tab_home"
        private const val TAG_DOWNLOADS = "tab_downloads"
    }
}
