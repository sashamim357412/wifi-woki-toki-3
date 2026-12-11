package com.example.hotspotwalkietalkie

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ChatMessage(
    val sender: String,
    val text: String? = null,
    val imagePath: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class GroupInfo(
    val name: String,
    val isLocked: Boolean,
    val peerIps: MutableSet<String> = mutableSetOf(),
    var lastSeen: Long = System.currentTimeMillis()
)

object ImageUtils {
    fun decodeSampledBitmap(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null

        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(path, options)

        options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
        options.inJustDecodeBounds = false
        return try {
            BitmapFactory.decodeFile(path, options)
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun calculateInSampleSize(
        options: BitmapFactory.Options,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        val (height, width) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    fun getImagesDir(context: Context): File {
        return File(context.filesDir, "walkie_images").apply {
            if (!exists()) mkdirs()
        }
    }
}

class ChatAdapter(
    private val items: MutableList<ChatMessage>,
    private val onImageClick: (String) -> Unit
) : RecyclerView.Adapter<ChatAdapter.MessageHolder>() {

    class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        val header: TextView = view.findViewById(R.id.tvSenderHeader)
        val body: TextView = view.findViewById(R.id.tvMessageBody)
        val image: ImageView = view.findViewById(R.id.ivMessageImage)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageHolder =
        MessageHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_chat_message, parent, false))

    override fun onBindViewHolder(holder: MessageHolder, position: Int) {
        val msg = items[position]
        holder.header.text = "@${msg.sender} • " +
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(msg.timestamp))
        holder.body.visibility = if (msg.text.isNullOrBlank()) View.GONE else View.VISIBLE
        holder.body.text = msg.text.orEmpty()
        if (!msg.imagePath.isNullOrBlank()) {
            val bitmap = ImageUtils.decodeSampledBitmap(msg.imagePath, 440, 320)
            holder.image.setImageBitmap(bitmap)
            holder.image.visibility = if (bitmap == null) View.GONE else View.VISIBLE
            holder.image.setOnClickListener { onImageClick(msg.imagePath) }
        } else {
            holder.image.setImageDrawable(null)
            holder.image.visibility = View.GONE
            holder.image.setOnClickListener(null)
        }
    }

    override fun getItemCount(): Int = items.size

    fun addMessage(message: ChatMessage) {
        items.add(message)
        if (items.size > 50) items.removeAt(0)
        notifyDataSetChanged()
    }

    fun replaceAll(messages: List<ChatMessage>) {
        val snapshot = messages.takeLast(50).toList()
        items.clear()
        items.addAll(snapshot)
        notifyDataSetChanged()
    }
}
