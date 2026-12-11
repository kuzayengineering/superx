package com.myAllVideoBrowser.ui.main.video

import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.core.view.get
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.model.LocalVideo
import com.myAllVideoBrowser.databinding.FragmentVideoBinding
import com.myAllVideoBrowser.ui.component.adapter.VideoAdapter
import com.myAllVideoBrowser.ui.component.adapter.VideoListener
import com.myAllVideoBrowser.ui.component.dialog.showRenameVideoDialog
import com.myAllVideoBrowser.ui.main.base.BaseFragment
import com.myAllVideoBrowser.ui.main.home.MainActivity
import com.myAllVideoBrowser.ui.main.player.VideoPlayerActivity
import com.myAllVideoBrowser.ui.main.player.VideoPlayerFragment
import com.myAllVideoBrowser.ui.main.progress.WrapContentLinearLayoutManager
import com.myAllVideoBrowser.ui.main.video.VideoViewModel.Companion.FILE_EXIST_ERROR_CODE
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.IntentUtil
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

class VideoFragment : BaseFragment() {

    companion object {
        fun newInstance() = VideoFragment()
    }

    private var disposable: Disposable? = null

    @Inject
    lateinit var viewModelFactory: ViewModelProvider.Factory

    @Inject
    lateinit var intentUtil: IntentUtil

    @Inject
    lateinit var fileUtil: FileUtil

    @Inject
    lateinit var appUtil: AppUtil

    @Inject
    lateinit var mainActivity: MainActivity

    private lateinit var dataBinding: FragmentVideoBinding

    private lateinit var videoViewModel: VideoViewModel

    private lateinit var videoAdapter: VideoAdapter

    private var backPressedCallback: OnBackPressedCallback? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        videoViewModel = ViewModelProvider(this, viewModelFactory)[VideoViewModel::class.java]
        videoAdapter = VideoAdapter(emptyList(), videoListener, fileUtil)

        dataBinding = FragmentVideoBinding.inflate(inflater, container, false).apply {
            val managerL =
                WrapContentLinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)

            this.lifecycleOwner = viewLifecycleOwner
            this.viewModel = videoViewModel
            this.mainViewModel = mainActivity.mainViewModel
            this.rvVideo.layoutManager = managerL
            this.rvVideo.adapter = videoAdapter
            this.rvVideo.isClickable = true
            this.clContent.isClickable = true
            this.isSelectionMode = false
            this.isAllSelected = false
        }

        videoViewModel.shareEvent.observe(viewLifecycleOwner) { uri ->
            intentUtil.shareVideo(requireContext(), uri)
        }

        setupSelectionControls()
        setupNavigationObservers()
        setupCheckDownloads()

        return dataBinding.root
    }

    // "Check recent downloads": find videos that can't play all the way through.
    private fun setupCheckDownloads() {
        val toolbar = dataBinding.toolbar
        toolbar.inflateMenu(R.menu.menu_video_tab)
        toolbar.menu.findItem(R.id.item_check_downloads)?.icon?.setTint(
            com.google.android.material.color.MaterialColors.getColor(
                toolbar, com.google.android.material.R.attr.colorOnSurface
            )
        )
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.item_check_downloads) {
                checkRecentDownloads()
                true
            } else false
        }
    }

    private fun checkRecentDownloads() {
        val ctx = context ?: return
        val all = videoViewModel.localVideos.value ?: emptyList()
        if (all.isEmpty()) {
            Toast.makeText(ctx, R.string.check_downloads_none, Toast.LENGTH_SHORT).show()
            return
        }
        // "Recent" = changed in the last 30 days; if none, the newest 20.
        fun modified(v: LocalVideo): Long = try {
            if (v.uri.scheme == "file") File(v.uri.path ?: "").lastModified() else 0L
        } catch (_: Throwable) {
            0L
        }
        val monthAgo = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
        val newestFirst = all.sortedByDescending { modified(it) }
        val toCheck = newestFirst.filter { modified(it) >= monthAgo }.ifEmpty { newestFirst.take(20) }

        val progress = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.check_downloads)
            .setMessage(getString(R.string.check_downloads_progress, 0, toCheck.size))
            .setCancelable(false)
            .show()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val problems = mutableListOf<Pair<LocalVideo, String>>()
            toCheck.forEachIndexed { i, video ->
                withContext(Dispatchers.Main) {
                    progress.setMessage(getString(R.string.check_downloads_progress, i + 1, toCheck.size))
                }
                val result = com.myAllVideoBrowser.util.MediaCheck.checkPlayable(ctx, video.uri)
                result.problem?.let { problems.add(video to it) }
            }
            // Look up where each broken video came from, so it can be fetched again.
            val sources = problems.associate { (video, _) ->
                video to com.myAllVideoBrowser.data.local.DownloadSourceStore.findForFile(video.name)
            }
            withContext(Dispatchers.Main) {
                progress.dismiss()
                showCheckResults(toCheck.size, problems, sources)
            }
        }
    }

    private fun showCheckResults(
        checked: Int,
        problems: List<Pair<LocalVideo, String>>,
        sources: Map<LocalVideo, com.myAllVideoBrowser.data.local.room.entity.VideoInfo?>
    ) {
        val ctx = context ?: return
        if (problems.isEmpty()) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.check_downloads)
                .setMessage(getString(R.string.check_downloads_all_ok, checked))
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        val canRetry = problems.filter { sources[it.first] != null }
        val cannotRetry = problems.size - canRetry.size
        val text = buildString {
            append(getString(R.string.check_downloads_found, problems.size, checked))
            append("\n\n")
            problems.forEach { (video, problem) ->
                append("• ${video.name}\n   $problem\n")
                if (sources[video] == null) {
                    append("   ${getString(R.string.check_downloads_no_source)}\n")
                }
                append("\n")
            }
            if (canRetry.isNotEmpty()) {
                append(getString(R.string.check_downloads_can_retry, canRetry.size))
            }
            if (cannotRetry > 0) {
                if (canRetry.isNotEmpty()) append("\n\n")
                append(getString(R.string.check_downloads_advice))
            }
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.check_downloads)
            .setMessage(text)
            .setNegativeButton(R.string.check_downloads_delete_broken) { _, _ ->
                showDeleteConfirmationDialog {
                    problems.forEach { (video, _) -> videoViewModel.deleteVideo(ctx, video) }
                }
            }
        if (canRetry.isNotEmpty()) {
            dialog.setPositiveButton(
                getString(R.string.check_downloads_retry, canRetry.size)
            ) { _, _ -> downloadAgain(canRetry.map { it.first to sources[it.first]!! }) }
            dialog.setNeutralButton(R.string.check_downloads_close, null)
        } else {
            dialog.setPositiveButton(R.string.ok, null)
        }
        dialog.show()
    }

    /** Replaces each broken video with a fresh download from the same source. */
    private fun downloadAgain(
        items: List<Pair<LocalVideo, com.myAllVideoBrowser.data.local.room.entity.VideoInfo>>
    ) {
        val ctx = context ?: return
        val progressViewModel = mainActivity.progressViewModel
        items.forEach { (video, source) ->
            // Remove the broken copy first so the new one gets the same name.
            videoViewModel.deleteVideo(ctx, video)
            progressViewModel.downloadVideo(
                ctx, com.myAllVideoBrowser.data.local.DownloadSourceStore.freshCopy(source)
            )
        }
        Toast.makeText(
            ctx, getString(R.string.check_downloads_retry_started, items.size), Toast.LENGTH_LONG
        ).show()
    }

    private fun setupNavigationObservers() {
        mainActivity.mainViewModel.isBrowserCurrent.observe(viewLifecycleOwner) {
            if (videoAdapter.isSelectionMode) {
                exitSelectionMode()
            }
        }
        mainActivity.mainViewModel.currentItem.observe(viewLifecycleOwner) {
            if (videoAdapter.isSelectionMode) {
                exitSelectionMode()
            }
        }
        mainActivity.mainViewModel.openNavDrawerEvent.observe(viewLifecycleOwner) {
            if (videoAdapter.isSelectionMode) {
                exitSelectionMode()
            }
        }
    }

    override fun onDestroyView() {
        backPressedCallback?.remove()
        backPressedCallback = null

        disposable?.dispose()
        disposable = null

        dataBinding.let {
            it.cbSelectAll.setOnClickListener(null)
            it.btnDeleteSelected.setOnClickListener(null)
            it.rvVideo.setOnClickListener(null)
            it.clContent.setOnClickListener(null)
            it.root.setOnClickListener(null)
        }
        super.onDestroyView()
    }

    private fun setupSelectionControls() {
        dataBinding.cbSelectAll.setOnClickListener {
            if (dataBinding.cbSelectAll.isChecked) {
                videoAdapter.selectAll()
            } else {
                videoAdapter.deselectAll()
            }
            updateSelectionState()
        }

        dataBinding.btnDeleteSelected.setOnClickListener {
            showDeleteConfirmationDialog {
                val selectedIds = videoAdapter.selectedItems.toList()
                val videosToDelete =
                    videoViewModel.localVideos.value?.filter { selectedIds.contains(it.id) }
                videosToDelete?.forEach { video ->
                    context?.let { videoViewModel.deleteVideo(it, video) }
                }
                exitSelectionMode()
            }
        }

        val exitSelectionClickListener = View.OnClickListener {
            if (videoAdapter.isSelectionMode) {
                exitSelectionMode()
            }
        }

        dataBinding.rvVideo.setOnClickListener(exitSelectionClickListener)
        dataBinding.clContent.setOnClickListener(exitSelectionClickListener)
        dataBinding.root.setOnClickListener(exitSelectionClickListener)

        backPressedCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (videoAdapter.isSelectionMode) {
                    exitSelectionMode()
                } else {
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                }
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            backPressedCallback!!
        )
    }

    private fun showDeleteConfirmationDialog(onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.delete)
            .setPositiveButton(R.string.delete) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.all_text_cancel, null)
            .show()
    }

    private fun exitSelectionMode() {
        videoAdapter.isSelectionMode = false
        videoAdapter.deselectAll()
        dataBinding.isSelectionMode = false
        dataBinding.isAllSelected = false
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        videoViewModel.start()
        handleUIEvents()
        handleIfStartedFromNotification()
    }

    private fun handleUIEvents() {
        videoViewModel.apply {
            renameErrorEvent.observe(viewLifecycleOwner) { errorCode ->
                val errorMessage =
                    if (errorCode == FILE_EXIST_ERROR_CODE) R.string.video_rename_exist else R.string.video_rename_invalid
                activity?.runOnUiThread {
                    Toast.makeText(context, context?.getString(errorMessage), Toast.LENGTH_SHORT)
                        .show()
                }
            }
        }
    }

    private fun handleIfStartedFromNotification() {
        mainActivity.mainViewModel.openDownloadedVideoEvent.observe(viewLifecycleOwner) { downloadFilename ->
            if (videoAdapter.isSelectionMode) {
                exitSelectionMode()
            }
            disposable?.dispose()
            disposable = null
            disposable =
                videoViewModel.findVideoByName(downloadFilename).subscribeOn(Schedulers.io())
                    .observeOn(Schedulers.single()).subscribe { video ->
                        startVideo(video)
                    }
        }
    }

    private val videoListener = object : VideoListener {
        override fun onItemClicked(localVideo: LocalVideo) {
            if (videoAdapter.isSelectionMode) {
                videoAdapter.toggleSelection(localVideo.id)
                updateSelectionState()
            } else {
                startVideo(localVideo)
            }
        }

        override fun onMenuClicked(view: View, localVideo: LocalVideo) {
            showPopupMenu(view, localVideo)
        }

        override fun onItemLongClicked(localVideo: LocalVideo) {
            if (!videoAdapter.isSelectionMode) {
                videoAdapter.isSelectionMode = true
                videoAdapter.toggleSelection(localVideo.id)
                dataBinding.isSelectionMode = true
                updateSelectionState()
            }
        }

        override fun onItemSelected(localVideo: LocalVideo, isSelected: Boolean) {
            videoAdapter.toggleSelection(localVideo.id)
            updateSelectionState()
        }
    }

    private fun updateSelectionState() {
        val totalItems = videoViewModel.localVideos.value?.size ?: 0
        val selectedCount = videoAdapter.selectedItems.size
        dataBinding.isAllSelected = totalItems > 0 && selectedCount == totalItems
    }

    private fun showPopupMenu(view: View, video: LocalVideo) {
        val popupMenu = PopupMenu(view.context, view)

        popupMenu.menuInflater.inflate(R.menu.menu_video, popupMenu.menu)
        popupMenu.setForceShowIcon(true)
        val isInHiddenFolder = isVideoInHiddenFolderFolder(video)
        popupMenu.menu.findItem(R.id.item_move_to_downloads)?.isVisible = isInHiddenFolder
        popupMenu.menu.findItem(R.id.item_move_to_private)?.isVisible = !isInHiddenFolder
        popupMenu.show()

        popupMenu.setOnMenuItemClickListener { arg0 ->
            when (arg0.itemId) {
                R.id.item_rename -> {
                    showRenameVideoDialog(
                        view.context, appUtil, video.name
                    ) { v ->
                        with(v as EditText) {
                            val newName = v.text.toString().trim()
                            videoViewModel.renameVideo(
                                v.context, video.uri, File(newName).nameWithoutExtension + ".mp4"
                            )
                        }
                    }
                    true
                }

                R.id.item_open_with -> {
                    startVideoWith(video)
                    true
                }

                R.id.item_delete -> {
                    showDeleteConfirmationDialog {
                        context?.let { videoViewModel.deleteVideo(it, video) }
                    }
                    true
                }

                R.id.item_share -> {
                    videoViewModel.shareEvent.value = video.uri
                    true
                }

                R.id.item_open_in_folder -> {
                    true
                }

                R.id.item_move_to_downloads -> {
                    val targetDir =
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val target = File(targetDir, video.name)

                    if (target.exists()) {
                        Toast.makeText(
                            requireContext(),
                            R.string.filename_already_exists,
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnMenuItemClickListener true
                    }

                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        videoViewModel.setLoading(true)
                        try {
                            val isSuccess =
                                fileUtil.moveMedia(requireContext(), video.uri, target.toUri())
                            withContext(Dispatchers.Main) {
                                val msg =
                                    if (isSuccess) R.string.media_move_success else R.string.media_move_error
                                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Throwable) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    requireContext(),
                                    R.string.media_move_error,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } finally {
                            videoViewModel.setLoading(false)
                        }
                    }
                    true
                }

                R.id.item_move_to_private -> {
                    val targetDir = File(requireContext().filesDir, FileUtil.FOLDER_NAME)
                    if (!targetDir.exists()) {
                        targetDir.mkdirs()
                    }
                    val target = File(targetDir, video.name)

                    if (target.exists()) {
                        Toast.makeText(
                            requireContext(),
                            R.string.filename_already_exists,
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnMenuItemClickListener true
                    }

                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        videoViewModel.setLoading(true)
                        try {
                            val isSuccess =
                                fileUtil.moveMedia(requireContext(), video.uri, target.toUri())
                            withContext(Dispatchers.Main) {
                                val msg =
                                    if (isSuccess) R.string.media_move_success else R.string.media_move_error
                                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Throwable) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    requireContext(),
                                    R.string.media_move_error,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } finally {
                            videoViewModel.setLoading(false)
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun startVideo(localVideo: LocalVideo) {
        startActivity(
            Intent(
                requireContext(), VideoPlayerActivity::class.java
            ).apply {
                putExtra(VideoPlayerFragment.VIDEO_NAME, localVideo.name)
                putExtra(
                    VideoPlayerFragment.VIDEO_URL, localVideo.uri.toString()
                )
            })
    }

    private fun isVideoInHiddenFolderFolder(video: LocalVideo): Boolean {
        if (video.uri.scheme != "file") {
            return false
        }

        return try {
            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val videoParentDir = video.uri.toFile().parentFile
            videoParentDir != null && videoParentDir.absolutePath != downloadsDir.absolutePath
        } catch (e: Throwable) {
            false
        }
    }


    private fun startVideoWith(localVideo: LocalVideo) {
        val intent = Intent(Intent.ACTION_VIEW)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context?.let {
            val fileSupported = fileUtil.isFileApiSupportedByUri(it, localVideo.uri)
            if (fileSupported && localVideo.uri.scheme == "file") {
                try {
                    val videoUri = FileProvider.getUriForFile(
                        requireContext(),
                        requireContext().applicationContext.packageName + ".provider",
                        localVideo.uri.toFile()
                    )
                    intent.setDataAndType(videoUri, "video/mp4")
                } catch (e: Throwable) {
                    intent.setDataAndType(localVideo.uri, "video/mp4")
                }
            } else {
                intent.setDataAndType(localVideo.uri, "video/mp4")
            }
        }

        context?.startActivity(intent)
    }
}
