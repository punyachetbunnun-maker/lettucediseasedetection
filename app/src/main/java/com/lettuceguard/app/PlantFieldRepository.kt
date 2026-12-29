package com.lettuceguard.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Color
import android.location.Location

data class MappedPlant(
    val id: Long = 0,
    val latitude: Double,
    val longitude: Double,
    val diseaseType: String, // "healthy" or "Powdery_mildew" ("Downy_mildew" only in pins saved by older app versions)
    val confidence: Float,
    val timestamp: Long,
    val note: String = "",
    val imagePath: String? = null
) {
    val color: Int
        get() = when (diseaseType.lowercase().replace("_", " ")) {
            "downy mildew" -> Color.parseColor("#FF3D00") // Red
            "powdery mildew" -> Color.parseColor("#FFA000") // Amber
            "healthy" -> Color.parseColor("#00E676") // Green
            else -> Color.parseColor("#66BB6A")
        }

    val displayLabel: String
        get() = when (diseaseType.lowercase().replace("_", " ")) {
            "downy mildew" -> "Downy Mildew"
            "powdery mildew" -> "Powdery Mildew"
            "healthy" -> "Healthy"
            else -> diseaseType
        }
}

class PlantFieldRepository(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val DATABASE_NAME = "lettuce_field.db"
        private const val DATABASE_VERSION = 2
        private const val TABLE_PLANTS = "mapped_plants"

        private const val COL_ID = "id"
        private const val COL_LAT = "latitude"
        private const val COL_LNG = "longitude"
        private const val COL_DISEASE = "disease_type"
        private const val COL_CONF = "confidence"
        private const val COL_TIMESTAMP = "timestamp"
        private const val COL_NOTE = "note"
        private const val COL_IMAGE_PATH = "image_path"
    }

    override fun onCreate(db: SQLiteDatabase) {
        val createQuery = """
            CREATE TABLE $TABLE_PLANTS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_LAT REAL NOT NULL,
                $COL_LNG REAL NOT NULL,
                $COL_DISEASE TEXT NOT NULL,
                $COL_CONF REAL NOT NULL,
                $COL_TIMESTAMP INTEGER NOT NULL,
                $COL_NOTE TEXT,
                $COL_IMAGE_PATH TEXT
            )
        """.trimIndent()
        db.execSQL(createQuery)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE $TABLE_PLANTS ADD COLUMN $COL_IMAGE_PATH TEXT")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun addPlant(plant: MappedPlant): Long {
        val db = writableDatabase
        val values = ContentValues().apply {
            put(COL_LAT, plant.latitude)
            put(COL_LNG, plant.longitude)
            put(COL_DISEASE, plant.diseaseType)
            put(COL_CONF, plant.confidence)
            put(COL_TIMESTAMP, plant.timestamp)
            put(COL_NOTE, plant.note)
            put(COL_IMAGE_PATH, plant.imagePath)
        }
        return db.insert(TABLE_PLANTS, null, values)
    }

    fun getAllPlants(): List<MappedPlant> {
        val list = mutableListOf<MappedPlant>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_PLANTS,
            null,
            null,
            null,
            null,
            null,
            "$COL_TIMESTAMP ASC"
        )
        cursor.use {
            if (it.moveToFirst()) {
                val idIdx = it.getColumnIndexOrThrow(COL_ID)
                val latIdx = it.getColumnIndexOrThrow(COL_LAT)
                val lngIdx = it.getColumnIndexOrThrow(COL_LNG)
                val disIdx = it.getColumnIndexOrThrow(COL_DISEASE)
                val confIdx = it.getColumnIndexOrThrow(COL_CONF)
                val timeIdx = it.getColumnIndexOrThrow(COL_TIMESTAMP)
                val noteIdx = it.getColumnIndexOrThrow(COL_NOTE)
                val imgIdx = it.getColumnIndex(COL_IMAGE_PATH)

                do {
                    val imgPath = if (imgIdx >= 0) it.getString(imgIdx) else null
                    list.add(
                        MappedPlant(
                            id = it.getLong(idIdx),
                            latitude = it.getDouble(latIdx),
                            longitude = it.getDouble(lngIdx),
                            diseaseType = it.getString(disIdx),
                            confidence = it.getFloat(confIdx),
                            timestamp = it.getLong(timeIdx),
                            note = it.getString(noteIdx) ?: "",
                            imagePath = imgPath
                        )
                    )
                } while (it.moveToNext())
            }
        }
        return list
    }

    fun deletePlant(id: Long): Boolean {
        val db = writableDatabase
        return db.delete(TABLE_PLANTS, "$COL_ID = ?", arrayOf(id.toString())) > 0
    }

    fun clearAllPlants() {
        val db = writableDatabase
        db.delete(TABLE_PLANTS, null, null)
    }

    fun getPlantCount(): Int {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_PLANTS", null)
        cursor.use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    /**
     * Checks if a plant has already been logged within radiusMeters of (lat, lng)
     */
    fun hasNearbyPlant(lat: Double, lng: Double, radiusMeters: Float = 1.5f): Boolean {
        val all = getAllPlants()
        val results = FloatArray(1)
        for (plant in all) {
            Location.distanceBetween(lat, lng, plant.latitude, plant.longitude, results)
            if (results[0] < radiusMeters) {
                return true
            }
        }
        return false
    }
}
