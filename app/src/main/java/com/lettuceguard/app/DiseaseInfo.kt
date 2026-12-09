package com.lettuceguard.app

import android.graphics.Color

data class DiseaseAdvice(
    val title: String,
    val badgeColor: Int,
    val description: String,
    val managementTips: String
)

object DiseaseKnowledgeBase {

    private val HEALTHY = DiseaseAdvice(
        title = "Healthy Lettuce (Good Condition)",
        badgeColor = Color.parseColor("#00E676"),
        description = "Foliage exhibits vigorous chlorophyll pigmentation, uniform leaf margins, and intact cellular structure with no sign of fungal mycelium or necrosis.",
        managementTips = "• Continue balanced drip irrigation at the root zone.\n• Avoid overhead leaf wetting to deter fungal spore germination.\n• Monitor ambient humidity and ensure adequate row spacing."
    )

    private val DOWNY_MILDEW = DiseaseAdvice(
        title = "Downy Mildew (Bremia lactucae)",
        badgeColor = Color.parseColor("#FF3D00"),
        description = "Angular chlorotic (yellow) patches delimited by leaf veins on upper leaf surfaces, often accompanied by white fluffy fungal growth on the undersides.",
        managementTips = "• Immediately remove and safely dispose of severely infected outer leaves.\n• Transition from overhead watering to subsurface or drip irrigation.\n• Spray copper-based organic fungicides or systemic protectants early in the morning.\n• Ensure high greenhouse/field ventilation to keep leaves dry."
    )

    private val POWDERY_MILDEW = DiseaseAdvice(
        title = "Powdery Mildew (Golovinomyces sp.)",
        badgeColor = Color.parseColor("#FFA000"),
        description = "Superficial white powdery fungal patches across the upper leaf surfaces, leading to chlorosis, leaf curl, and stunted growth.",
        managementTips = "• Increase plant spacing to promote sunlight penetration and air circulation.\n• Apply potassium bicarbonate (organic fungicide) or sulfur-based sprays.\n• Keep soil moisture consistent; powdery mildew thrives in dry soils with humid leaf microclimates.\n• Sanitize shears and gardening tools between plants."
    )

    private val UNKNOWN = DiseaseAdvice(
        title = "Lettuce Leaf Detected",
        badgeColor = Color.parseColor("#66BB6A"),
        description = "Detection complete. Inspect the bounding boxes above for individual leaf health indications.",
        managementTips = "• Adjust the sensitivity slider if you need to detect subtle or faint leaf patterns."
    )

    fun getAdviceForLabel(label: String): DiseaseAdvice {
        return when (label.lowercase().replace("_", " ").trim()) {
            "downy mildew" -> DOWNY_MILDEW
            "powdery mildew" -> POWDERY_MILDEW
            "healthy" -> HEALTHY
            else -> UNKNOWN
        }
    }
}
