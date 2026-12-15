package org.tensorflow.lite.examples.soundclassifier

import android.content.Context
import android.location.Location
import android.util.Log
import androidx.preference.PreferenceManager
import org.tensorflow.lite.Interpreter
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.LocalDate
import kotlin.math.ceil

interface GeoClassifierListener {
  fun onUpdateGeo(probabilities: FloatArray)
}

/**
 * Performs spatiotemporal classification.
  */
class GeoClassifier(
  context: Context,
  private val options: Options = Options()
): LocationHelperListener {
  internal var mContext: Context
  private var database: BirdDBHelper? = null
  init {
    this.mContext = context.applicationContext
    this.database = BirdDBHelper.getInstance(mContext)
  }
  class Options(
    /** Path of the .txt file, relative to the assets/ directory.  */
    val convertGeoFile: String = "convert_geo.txt",
    /** Path of the geo model .tflite file, relative to the assets/ directory.  */
    val geoModelPath: String = "metaModel.tflite",
    /** Probability value above which a class in the geo model is labeled as active (i.e., detected) */
    var geoProbabilityThreshold: Float = 0.03f,  //geoExclude from birdnet live app uses 0.03 as cut off
  )

  /** Names of the model's output classes.  */

  lateinit var convertGeoList: List<Int>

  private lateinit var geoInterpreter: Interpreter

  private var geoModelInputLength = 0

  private var geoModelNumClasses = 0


  private lateinit var geoPredictionProbs: FloatArray
  private lateinit var geoPredictionProbsMax: FloatArray

  private lateinit var geoInputBuffer: FloatBuffer

  init {
    LocationHelper.addListener(this)
    loadConvertGeoList(context)
    setupGeoInterpreter(context)
  }

  fun sendGeoProbs(probabilities: FloatArray) {
    for (hl in listeners) hl.onUpdateGeo(probabilities.copyOf())
  }
  private fun loadConvertGeoList(context: Context) {

    try {
      val reader =
        BufferedReader(InputStreamReader(context.assets.open(options.convertGeoFile)))
      val wordList = mutableListOf<String>()
      reader.useLines { lines ->
        lines.forEach {
          wordList.add(it.trim())
        }
      }
      convertGeoList = wordList.map { Integer.parseInt(it) }
    } catch (e: IOException) {
      Log.e(TAG, "Failed to read ${options.convertGeoFile}: ${e.message}")
    }
  }

  private fun setupGeoInterpreter(context: Context) {

    try {
      val geoModelFilePath = context.getDir("filesdir", Context.MODE_PRIVATE).absolutePath + "/"+ options.geoModelPath
      Log.i(TAG, "Trying to create TFLite buffer from $geoModelFilePath")
      val geoModelFile = File(geoModelFilePath)
      val tfliteBuffer: ByteBuffer = FileChannel.open(geoModelFile.toPath(), StandardOpenOption.READ).use { channel ->
        channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
      }
      Log.i(TAG, "Done creating TFLite geomodel buffer from $geoModelFilePath")

      geoInterpreter = Interpreter(tfliteBuffer, Interpreter.Options())
    } catch (e: IOException) {
      Log.e(TAG, "Failed to load TFLite geomodel - ${e.message}")
      return
    }
    // Inspect input and output specs.
    val geoInputShape = geoInterpreter.getInputTensor(0).shape()
    Log.i(TAG, "TFLite geomodel input shape: ${geoInputShape.contentToString()}")
    geoModelInputLength = geoInputShape[1]

    val geoOutputShape = geoInterpreter.getOutputTensor(0).shape()
    Log.i(TAG, "TFLite geomodel output shape: ${geoOutputShape.contentToString()}")
    geoModelNumClasses = geoOutputShape[1]

    // Fill the array with 1 initially.
    geoPredictionProbs = FloatArray(geoModelNumClasses) { 1f }
    geoInputBuffer = FloatBuffer.allocate(geoModelInputLength)

    geoPredictionProbsMapped = FloatArray(convertGeoList.size) { 1f }
  }

  fun runGeoInterpreter(location: Location) {
    val dayOfYear = LocalDate.now().dayOfYear
    val week = ceil( dayOfYear * 48.0 / 366.0) //model year has 48 weeks
    val lat = location.latitude.toFloat()
    val lon = location.longitude.toFloat()

    val geoOutputBuffer = FloatBuffer.allocate(geoModelNumClasses)

    val sharedPref = PreferenceManager.getDefaultSharedPreferences(mContext)
    val geoExtended= sharedPref.getBoolean("meta_extended", true)

    if (geoExtended) { // Only run for all 48 weeks if option is set
      geoPredictionProbsMax = FloatArray(geoModelNumClasses) { 0f }
      for (weekindex in 1..48) {

        // Prepare input buffer
        geoInputBuffer.put(0, lat)
        geoInputBuffer.put(1, lon)
        geoInputBuffer.put(2, weekindex.toFloat())
        geoInputBuffer.rewind()

        // Run interpreter
        geoOutputBuffer.clear()
        geoInterpreter.run(geoInputBuffer, geoOutputBuffer)
        geoOutputBuffer.rewind()
        // Update max values
        for (i in 0 until geoModelNumClasses) {
          val value = geoOutputBuffer.get(i)
          if (value > geoPredictionProbsMax[i]) {
            geoPredictionProbsMax[i] = value
          }
        }
      }
    }

    // Run for the current week
    geoInputBuffer.put(0, lat)
    geoInputBuffer.put(1, lon)
    geoInputBuffer.put(2, week.toFloat())
    geoInputBuffer.rewind()

    geoOutputBuffer.clear()
    geoInterpreter.run(geoInputBuffer, geoOutputBuffer)
    geoOutputBuffer.rewind()
    geoOutputBuffer.get(geoPredictionProbs)

    // If extended, run threshold logic for both current and max arrays
    if (geoExtended) {
      for (i in geoPredictionProbs.indices) {
        val blended = 0.5f * applyGeoWeight(geoPredictionProbs[i]) +
                0.5f * applyGeoWeight(geoPredictionProbsMax[i])
        geoPredictionProbs[i] = blended
      }
    } else {
      for (i in geoPredictionProbs.indices) {
        geoPredictionProbs[i] = applyGeoWeight(geoPredictionProbs[i])
      }
    }

    //Map to V2.4 model indices
    // 1. Clear buffer to prevent stale/NaN values
    geoPredictionProbsMapped.fill(0f)

    // 2. Map new → old indices
    for (newIdx in geoPredictionProbs.indices) {
      val oldIdx = convertGeoList.indexOf(newIdx)
      if (oldIdx in geoPredictionProbsMapped.indices) { // ✅ Handles -1 and out-of-bounds safely
        geoPredictionProbsMapped[oldIdx] = geoPredictionProbs[newIdx]
      } //Todo: handle oldIdx == -2 which means the geomodel does not have this species, but the BirdNet model has. Currently these are 0f
    }

    sendGeoProbs(geoPredictionProbsMapped)
  }

  private fun applyGeoWeight(prob: Float): Float {
    return when {
      prob >= options.geoProbabilityThreshold -> (0.5f + 0.5f*prob)  //mixture between geoExclude and geoMerge from birdnet live app
      else -> 0f
    }
  }

  override fun onUpdateLocation(location: Location?) {
    runGeoInterpreter(location!!)
  }

  companion object {
    fun addListener(toAdd: GeoClassifierListener) { listeners.add(toAdd) }
    private lateinit var geoPredictionProbsMapped: FloatArray
    private val listeners: MutableList<GeoClassifierListener> = ArrayList()
    fun getGeoProbs(): FloatArray? {
      return if (::geoPredictionProbsMapped.isInitialized) {
        geoPredictionProbsMapped.copyOf()
      } else {
        null // ✅ Safely returns null before initialization
      }
    }
    private const val TAG = "GeoClassifier"
  }
}



