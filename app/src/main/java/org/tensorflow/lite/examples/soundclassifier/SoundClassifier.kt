/*
 * Copyright 2021 The TensorFlow Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
// Modifications by woheller69

package org.tensorflow.lite.examples.soundclassifier

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.webkit.WebSettings
import android.widget.ImageView.ScaleType
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.examples.soundclassifier.databinding.ActivityMainBinding
import uk.me.berndporr.iirj.Butterworth
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Timer
import java.util.TimerTask
import kotlin.concurrent.scheduleAtFixedRate

/**
 * Performs classification on sound.
 *
 * <p>The API supports models which accept sound input via {@code AudioRecord} and one classification output tensor.
 * The output of the recognition is emitted as LiveData of Map.
 *
 */
class SoundClassifier(
  context: Context,
  binding: ActivityMainBinding,
  private val options: Options = Options()
): GeoModelListener {
  internal var mContext: Context
  internal var mBinding: ActivityMainBinding
  private var database: BirdDBHelper? = null
  init {
    this.mContext = context.applicationContext
    this.mBinding = binding
    this.database = BirdDBHelper.getInstance(mContext)
    GeoClassifier(mContext, GeoClassifier.Options())
  }
  class Options(
    /** Path of the .txt file, relative to the assets/ directory.  */
    val convertFile: String = "convert.txt",
    /** Path of the converted .tflite file, relative to the assets/ directory.  */
    val modelPath: String = "model.tflite",

    /** The required audio sample rate in Hz.  */
    val sampleRate: Int = 32000,

    /** Probability value above which a class is shown as image. (default 0.5) */
    var displayImageThreshold: Float = 0.65f,  //min must be > 0
  )

  var isRecording: Boolean = false
    private set

  var isClosed: Boolean = true
    private set


  /** Paused by user */
  var isPaused: Boolean = false
    set(value) {
      field = value
      if (value) stop() else start()
    }

  /** Names of the model's output classes.  */
  lateinit var labelList: List<String>
  lateinit var labelSciList: List<String>
  private lateinit var eBirdList: List<String>

  lateinit var convertList: List<Int>

  /** How many milliseconds between consecutive model inference calls.  */
  private var inferenceInterval = 800L

  /** The TFLite interpreter instance.  */
  private lateinit var interpreter: Interpreter

  /** Audio length (in # of PCM samples) required by the TFLite model.  */
  private var modelInputLength = 0

  /** Number of output classes of the TFLite model.  */
  private var modelNumClasses = 0


  /** Used to hold the real-time probabilities predicted by the model for the output classes.  */
  private lateinit var predictionProbs: FloatArray
  private lateinit var predictionProbsMapped: FloatArray
  private lateinit var geoPredictionProbsMapped: FloatArray

  /** Latest prediction latency in milliseconds.  */
  private var latestPredictionLatencyMs = 0f

  private var recognitionTask: TimerTask? = null

  /** Used to record audio samples. */
  private lateinit var audioRecord: AudioRecord

  /** Buffer that holds audio PCM sample that are fed to the TFLite model for inference.  */
  private lateinit var inputBuffer: FloatBuffer
  private lateinit var inputBufferSnapshot: FloatBuffer
  private lateinit var recognizerWorkingBuffer: FloatBuffer

  init {
    labelList = LabelFactory.commonLabels
    labelSciList = LabelFactory.scientificLabels
    eBirdList = LabelFactory.eBirdCodes
    GeoClassifier.addListener(this)
    loadConvertList(context)
    setupInterpreter(context)
  }

  /**
   * Starts sound classification, which triggers running of
   * `recordingThread` and `recognitionThread`.
   */
  fun start() {
    if (!isPaused) {
      startAudioRecord()
    }
  }

  /**
   * Stops sound classification, which triggers interruption of
   * `recognitionThread`.
   */
  fun stop() {
    if (isClosed || !isRecording) return
    recognitionTask?.cancel()

    audioRecord.stop()
    isRecording = false

  }

  private fun loadConvertList(context: Context) {

    try {
      val reader =
        BufferedReader(InputStreamReader(context.assets.open(options.convertFile)))
      val wordList = mutableListOf<String>()
      reader.useLines { lines ->
        lines.forEach {
          wordList.add(it.trim())
        }
      }
      convertList = wordList.map { Integer.parseInt(it) }
    } catch (e: IOException) {
      Log.e(TAG, "Failed to read ${options.convertFile}: ${e.message}")
    }
  }

  private fun setupInterpreter(context: Context) {
    try {
      val modelFilePath = context.getDir("filesdir", Context.MODE_PRIVATE).absolutePath + "/"+ options.modelPath
      Log.i(TAG, "Trying to create TFLite buffer from $modelFilePath")
      val modelFile = File(modelFilePath)
      val tfliteBuffer: ByteBuffer = FileChannel.open(modelFile.toPath(), StandardOpenOption.READ).use { channel ->
        channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
      }
      Log.i(TAG, "Done creating TFLite buffer from $modelFilePath")

      interpreter = Interpreter(tfliteBuffer, Interpreter.Options())
    } catch (e: IOException) {
      Log.e(TAG, "Failed to load TFLite model - ${e.message}")
      return
    }
    // Inspect input and output specs.
    val inputShape = interpreter.getInputTensor(0).shape()
    Log.i(TAG, "TFLite model input shape: ${inputShape.contentToString()}")
    //modelInputLength = inputShape[1]
    modelInputLength = 96000

    val outputShape = interpreter.getOutputTensor(0).shape()
    Log.i(TAG, "TFLite output shape: ${outputShape.contentToString()}")
    modelNumClasses = outputShape[1]

    // Fill the array with NaNs initially.
    predictionProbs = FloatArray(modelNumClasses) { Float.NaN }
    predictionProbsMapped = FloatArray(labelList.size) { Float.NaN }

    geoPredictionProbsMapped = GeoClassifier.getGeoProbs()
      ?: FloatArray(labelList.size) { 1f }

     inputBuffer = FloatBuffer.allocate(modelInputLength)

  }

  /** Start recording and triggers recognition.  */
  @Synchronized
  private fun startAudioRecord() {
    if (isRecording) return
    setupAudioRecord()
    isClosed = false
    isRecording = true
  }

  @SuppressLint("MissingPermission")  //Permission already requested in MainActivity
  private fun setupAudioRecord() {
    var bufferSize = AudioRecord.getMinBufferSize(
      options.sampleRate,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT
    )
    Log.i(TAG, "min buffer size = $bufferSize")
    if (bufferSize == AudioRecord.ERROR || bufferSize == AudioRecord.ERROR_BAD_VALUE) {
      bufferSize = options.sampleRate * 2
      Log.w(TAG, "bufferSize has error or bad value")
    }
    // The buffer of AudioRecord should be larger than what model requires.
    val modelRequiredBufferSize = 2 * modelInputLength * Short.SIZE_BYTES
    if (bufferSize < modelRequiredBufferSize) {
      bufferSize = modelRequiredBufferSize
    }
    Log.i(TAG, "bufferSize = $bufferSize")
    val sharedPref = PreferenceManager.getDefaultSharedPreferences(mContext)

    val audioSource = Integer.parseInt(sharedPref.getString("audio_source", MediaRecorder.AudioSource.UNPROCESSED.toString())!!)
    val sampleRate = options.sampleRate
    val channelConfig = AudioFormat.CHANNEL_IN_MONO
    val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    val audioRecordBuilder = AudioRecord.Builder()
      .setAudioSource(audioSource)
      .setAudioFormat(
        AudioFormat.Builder()
          .setSampleRate(sampleRate)
          .setChannelMask(channelConfig)
          .setEncoding(audioFormat)
          .build()
      )
      .setBufferSizeInBytes(bufferSize)

    audioRecord = audioRecordBuilder.build()

    if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
      Log.e(TAG, "AudioRecord failed to initialize")
      return
    }
    Log.i(TAG, "Successfully initialized AudioRecord")

    audioRecord.startRecording()
    Log.i(TAG, "Successfully started AudioRecord recording")

    // Start recognition (model inference) thread.
    startRecognitionLoop()
  }

  private fun loadAudio(audioBuffer: ShortArray): Int {
    when (
      val loadedSamples = audioRecord.read(
        audioBuffer, 0, audioBuffer.size, AudioRecord.READ_NON_BLOCKING
      )
    ) {
      AudioRecord.ERROR_INVALID_OPERATION -> {
        Log.w(TAG, "AudioRecord.ERROR_INVALID_OPERATION")
      }
      AudioRecord.ERROR_BAD_VALUE -> {
        Log.w(TAG, "AudioRecord.ERROR_BAD_VALUE")
      }
      AudioRecord.ERROR_DEAD_OBJECT -> {
        Log.w(TAG, "AudioRecord.ERROR_DEAD_OBJECT")
      }
      AudioRecord.ERROR -> {
        Log.w(TAG, "AudioRecord.ERROR")
      }
      else -> {
        return loadedSamples
      }
    }
    // No new sample was loaded.
    return 0
  }

  private fun startRecognitionLoop() {
    if (modelInputLength <= 0 || modelNumClasses <= 0) {
      Log.e(TAG, "Switches: Cannot start recognition because model is unavailable.")
      return
    }
    val sharedPref = PreferenceManager.getDefaultSharedPreferences(mContext)
    val highPass = sharedPref.getInt("high_pass",0)
    val butterworth = Butterworth()
    butterworth.highPass(6, options.sampleRate*1.0, highPass.toDouble())

    val circularBuffer = ShortArray(modelInputLength)

    var j = 0 // Indices for the circular buffer next write

    recognitionTask = Timer().scheduleAtFixedRate(inferenceInterval, inferenceInterval) task@{

      val recordingBuffer = ShortArray(modelInputLength)

      // Load new audio samples
      val sampleCounts = loadAudio(recordingBuffer)
      if (sampleCounts == 0) {
        return@task
      }


      // Copy new data into the circular buffer
      for (i in 0 until sampleCounts) {
        circularBuffer[j] = recordingBuffer[i]
        j = (j + 1) % circularBuffer.size
      }

      // Feed data to the input buffer.
      var samplesAreAllZero = true
      for (i in 0 until modelInputLength) {
          val s = circularBuffer[(i + j) % modelInputLength]
        if (samplesAreAllZero && s.toInt() != 0) {
          samplesAreAllZero = false
        }
        if (highPass==0)  inputBuffer.put(i, s.toFloat())
        else inputBuffer.put(i, butterworth.filter(s.toDouble()).toFloat())
      }

      if (samplesAreAllZero) {
        Log.w(TAG, mContext.resources.getString(R.string.samples_zero))
        Handler(Looper.getMainLooper()).post {
          Toast.makeText(mContext,mContext.resources.getString(R.string.samples_zero),Toast.LENGTH_SHORT).show()
        }

        return@task
      }

      if (mBinding.progressHorizontal.isIndeterminate) {   //if start/stop button set to "running"

        inputBufferSnapshot = deepCopy(inputBuffer) //create independent snapshot of inputBuffer

        recognizeAndDisplay(inputBufferSnapshot)
      }
    }
  }

  fun recognizeAndDisplay(buffer: FloatBuffer) {
    val outputBuffer = FloatBuffer.allocate(modelNumClasses)
    val t0 = SystemClock.elapsedRealtimeNanos()
    recognizerWorkingBuffer = buffer.duplicate()
    recognizerWorkingBuffer.rewind()
    outputBuffer.rewind()

    val newShape = intArrayOf(1, 96000)
    interpreter.resizeInput(0, newShape)
    interpreter.allocateTensors()
    interpreter.run(recognizerWorkingBuffer, outputBuffer)
    outputBuffer.rewind()
    outputBuffer.get(predictionProbs) // Copy data to predictionProbs.

//  Map to V2.4 model indices
// 🔹 1. Clear buffer to prevent stale/NaN values
    predictionProbsMapped.fill(0f)

// 🔹 2. Map new → old indices
    for (newIdx in predictionProbs.indices) {
      val oldIdx = convertList.indexOf(newIdx)
      if (oldIdx in predictionProbsMapped.indices) { // ✅ Handles -1 and out-of-bounds safely
        predictionProbsMapped[oldIdx] = predictionProbs[newIdx]
      }
    }

    val geoInfluence = mBinding.geoInfluenceSlider.value / 100.0f

    val probList = mutableListOf<Float>()
    for (i in predictionProbsMapped.indices) {
      probList.add(predictionProbsMapped[i]*( 1- geoInfluence + geoInfluence* geoPredictionProbsMapped[i]))  //sigmoid obviously already applied.
    }

    probList.withIndex().also {
      val max = it.maxByOrNull { entry -> entry.value }
      val timeInMillis = System.currentTimeMillis()
      updateTextView(max, mBinding.text1, timeInMillis)
      updateImage(max)
      //after finding the maximum probability and its corresponding label (max), we filter out that entry from the list of entries before finding the second highest probability (secondMax)
      val secondMax = it.filterNot { entry -> entry == max }.maxByOrNull { entry -> entry.value }
      updateTextView(secondMax, mBinding.text2, timeInMillis)
    }

    latestPredictionLatencyMs =
      ((SystemClock.elapsedRealtimeNanos() - t0) / 1e6).toFloat()
  }

  private fun updateImage(max: IndexedValue<Float>?) {
    val sharedPref = PreferenceManager.getDefaultSharedPreferences(mContext)
    if (sharedPref.getBoolean("show_images", false)){
      Handler(Looper.getMainLooper()).post {

        val url =
          if (max!!.value > options.displayImageThreshold && !eBirdList[max.index].startsWith("t-")) {
            "https://birdnet.cornell.edu/taxonomy/api/image/" + eBirdList[max.index]
          } else {
            mBinding.webview.url
          }

        if (url == null || url == "about:blank") {
          mBinding.webview.setVisibility(View.GONE)
          mBinding.icon.setVisibility(View.VISIBLE)
          mBinding.icon.setScaleType(ScaleType.CENTER)
          mBinding.icon.setImageDrawable(ContextCompat.getDrawable(mContext, R.drawable.icon_large))
          mBinding.webviewUrl.setText("")
          mBinding.webviewUrl.setVisibility(View.GONE)
          mBinding.webviewName.setText("")
          mBinding.webviewName.setVisibility(View.GONE)
          mBinding.webviewLatinname.setText("")
          mBinding.webviewLatinname.setVisibility(View.GONE)
          mBinding.webviewReload.setVisibility(View.GONE)
        } else {
          if (mBinding.webview.url != url) {
            mBinding.webview.setVisibility(View.INVISIBLE)
            mBinding.webview.settings.setCacheMode(WebSettings.LOAD_CACHE_ELSE_NETWORK)
            mBinding.webview.settings.setUseWideViewPort(true)
            mBinding.webview.setInitialScale(1)
            mBinding.webview.loadUrl("javascript:document.open();document.close();")  //clear view
            mBinding.webview.loadUrl(url)
            mBinding.webviewUrl.setText(url)
            mBinding.webviewUrl.setVisibility(View.VISIBLE)
            mBinding.webviewName.setText(labelList[max.index])
            mBinding.webviewLatinname.setText(labelSciList[max.index])
            mBinding.webviewLatinname.setVisibility(View.VISIBLE)
            mBinding.webviewName.setVisibility(View.VISIBLE)
            mBinding.webviewReload.setVisibility(View.VISIBLE)
            mBinding.icon.setVisibility(View.GONE)
          }
        }
      }
    } else {
      Handler(Looper.getMainLooper()).post {
        mBinding.webview.setVisibility(View.GONE)
        mBinding.icon.setVisibility(View.VISIBLE)
        mBinding.webview.loadUrl("about:blank")
        mBinding.webviewUrl.setText("")
        mBinding.webviewUrl.setVisibility(View.GONE)
        mBinding.webviewName.setText("")
        mBinding.webviewName.setVisibility(View.GONE)
        mBinding.webviewLatinname.setText("")
        mBinding.webviewLatinname.setVisibility(View.GONE)
        mBinding.webviewReload.setVisibility(View.GONE)
        if (sharedPref.getBoolean("show_spectrogram", false)){
          mBinding.icon.setImageBitmap(MelSpectrogram.getMelBitmap(recognizerWorkingBuffer.duplicate(), options.sampleRate, !mBinding.progressHorizontal.isIndeterminate))
          mBinding.icon.setScaleType(ScaleType.FIT_XY)
        }
      }
    }
  }

  private fun updateTextView(element: IndexedValue<Float>?, tv: TextView, timeInMillis: Long) {
    val sharedPref = PreferenceManager.getDefaultSharedPreferences(mContext)
    if (element != null && element.value > sharedPref.getInt("model_threshold", 30)/100.0) {
      val label =
        labelList[element.index]  //show in locale language
      Handler(Looper.getMainLooper()).post {
        tv.setText(label + "  " + Math.round(element.value * 100.0) + "%")
        if (element.value < 0.3) tv.setBackgroundResource(R.drawable.oval_red_dotted)
        else if (element.value < 0.5) tv.setBackgroundResource(R.drawable.oval_red)
        else if (element.value < 0.65) tv.setBackgroundResource(R.drawable.oval_orange)
        else if (element.value < 0.8) tv.setBackgroundResource(R.drawable.oval_yellow)
        else tv.setBackgroundResource(R.drawable.oval_green)
        val currentLocation = LocationHelper.getPreciseLocation()
        database?.addEntry(label, currentLocation.latitude.toFloat(), currentLocation.longitude.toFloat(), element.index, element.value, timeInMillis)
        if (sharedPref.getBoolean("write_wav",false)) WavUtils.createWaveFile(timeInMillis, recognizerWorkingBuffer.duplicate(), options.sampleRate,1,2)
        if (sharedPref.getBoolean("play_sound",false)) PlayNotification.playSound(mContext);
      }
    } else {
      Handler(Looper.getMainLooper()).post {
        tv.setText("")
        tv.setBackgroundResource(0)
      }
    }
  }

  fun getInputBufferSnapshot(): FloatBuffer{
    return deepCopy(inputBufferSnapshot)
  }

  //Create an independent copy of a FloatBuffer
  fun deepCopy(original: FloatBuffer): FloatBuffer {
    val copy = FloatBuffer.allocate(original.capacity())     // Create a new buffer with the same capacity
    val originalCopy = original.duplicate()     // Create a duplicate to safely manipulate position/limit
    originalCopy.position(0)     // Reset to copy the full buffer content
    originalCopy.limit(originalCopy.capacity())
    copy.put(originalCopy)     // Copy data into the new buffer
    copy.flip()     // Prepare the copy for reading
    return copy
  }


  override fun onUpdateGeo(probabilities: FloatArray) {
    geoPredictionProbsMapped = probabilities
  }

  companion object {
    private const val TAG = "SoundClassifier"
  }
}



