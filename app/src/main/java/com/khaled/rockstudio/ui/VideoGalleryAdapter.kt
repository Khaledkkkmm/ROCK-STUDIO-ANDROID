package com.khaled.rockstudio.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.khaled.rockstudio.R
import com.khaled.rockstudio.data.VideoGalleryRepo
import com.khaled.rockstudio.data.VideoItem
import com.khaled.rockstudio.databinding.ItemVideoCardBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VideoGalleryAdapter(
    private val scope: CoroutineScope,
    private val onPlay: (VideoItem) -> Unit,
    private val onShare: (VideoItem) -> Unit,
    private val onRename: (VideoItem) -> Unit,
    private val onDelete: (VideoItem) -> Unit
) : RecyclerView.Adapter<VideoGalleryAdapter.VideoVH>() {

    private var items: List<VideoItem> = emptyList()

    fun submit(list: List<VideoItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoVH {
        val binding = ItemVideoCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VideoVH(binding)
    }

    override fun onBindViewHolder(holder: VideoVH, position: Int) {
        val item = items[position]
        holder.bind(item)
    }

    override fun getItemCount(): Int = items.size

    inner class VideoVH(private val b: ItemVideoCardBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: VideoItem) {
            b.videoTitle.text = item.title
            b.videoMeta.text = item.sizeLabel
            b.videoDuration.text = item.durationLabel
            b.videoThumb.setImageResource(R.drawable.lion_2027)
            b.videoThumb.tag = item.uri.toString()

            scope.launch {
                val bmp = VideoGalleryRepo.loadThumbnail(b.root.context, item)
                if (bmp != null && b.videoThumb.tag == item.uri.toString()) {
                    withContext(Dispatchers.Main) {
                        b.videoThumb.setImageBitmap(bmp)
                    }
                }
            }

            b.videoThumb.setOnClickListener { onPlay(item) }
            b.btnVidPlay.setOnClickListener { onPlay(item) }
            b.btnVidShare.setOnClickListener { onShare(item) }
            b.btnVidRename.setOnClickListener { onRename(item) }
            b.btnVidDelete.setOnClickListener { onDelete(item) }
        }
    }
}
