package com.lettuceguard.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.lettuceguard.app.databinding.ItemPinnedPlantBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PinnedPlantAdapter(
    private var plantList: List<MappedPlant> = emptyList(),
    private val onPlantClick: (MappedPlant) -> Unit,
    private val onPlantDelete: ((MappedPlant) -> Unit)? = null
) : RecyclerView.Adapter<PinnedPlantAdapter.PlantViewHolder>() {

    private val dateFormat = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault())
    private val adapterScope = CoroutineScope(Dispatchers.Main + Job())

    fun submitList(newList: List<MappedPlant>) {
        plantList = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PlantViewHolder {
        val binding = ItemPinnedPlantBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return PlantViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PlantViewHolder, position: Int) {
        holder.bind(plantList[position], position + 1)
    }

    override fun getItemCount(): Int = plantList.size

    inner class PlantViewHolder(private val binding: ItemPinnedPlantBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var loadJob: Job? = null

        fun bind(plant: MappedPlant, indexNumber: Int) {
            binding.tvPlantIndex.text = "#$indexNumber"
            val advice = DiseaseKnowledgeBase.getAdviceForLabel(plant.diseaseType)
            val confPct = (plant.confidence * 100).toInt()

            binding.tvPlantDiseaseBadge.text = "${plant.displayLabel} • $confPct%"
            binding.tvPlantDiseaseBadge.setTextColor(plant.color)
            binding.cardThumbFrame.strokeColor = plant.color

            binding.tvPlantTimestamp.text = "📅 ${dateFormat.format(Date(plant.timestamp))}"
            binding.tvPlantCoordinates.text = String.format(
                Locale.US,
                "📍 %.6f, %.6f",
                plant.latitude,
                plant.longitude
            )

            // Cancel any previous image load for recycled views
            loadJob?.cancel()

            // Load plant image asynchronously
            val imagePath = plant.imagePath
            if (!imagePath.isNullOrEmpty() && File(imagePath).exists()) {
                loadJob = adapterScope.launch {
                    val bitmap = withContext(Dispatchers.IO) {
                        loadSampledBitmap(imagePath, 160, 160)
                    }
                    if (bitmap != null) {
                        binding.ivPlantThumb.setImageBitmap(bitmap)
                    } else {
                        binding.ivPlantThumb.setImageResource(R.drawable.ic_lettuce_cartoon)
                    }
                }
            } else {
                binding.ivPlantThumb.setImageResource(R.drawable.ic_lettuce_cartoon)
            }

            binding.btnDeletePinnedPlant.setOnClickListener {
                onPlantDelete?.invoke(plant)
            }

            binding.root.setOnClickListener {
                onPlantClick(plant)
            }
        }
    }

    companion object {
        fun loadSampledBitmap(path: String, reqW: Int, reqH: Int): Bitmap? {
            return try {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, options)

                var inSampleSize = 1
                val h = options.outHeight
                val w = options.outWidth
                if (h > reqH || w > reqW) {
                    val halfH = h / 2
                    val halfW = w / 2
                    while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                        inSampleSize *= 2
                    }
                }

                val decodeOptions = BitmapFactory.Options().apply {
                    this.inSampleSize = inSampleSize
                }
                BitmapFactory.decodeFile(path, decodeOptions)
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
    }
}
