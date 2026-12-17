package org.tensorflow.lite.examples.soundclassifier

import android.content.Context
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.webkit.WebSettings
import androidx.core.widget.doOnTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import org.tensorflow.lite.examples.soundclassifier.databinding.ActivityBirdInfoBinding
import kotlin.math.round


class BirdInfoActivity : BaseActivity(), GeoClassifierListener, LocationHelperListener {

    private lateinit var binding: ActivityBirdInfoBinding
    private lateinit var database: BirdDBHelper
    private lateinit var adapter: RecyclerOverviewListAdapterBirdInfo
    private lateinit var labelList: List<String>
    private lateinit var labelSciList: List<String>
    private lateinit var eBirdList: List<String>
    private lateinit var mContext: Context
    private lateinit var allBirdsList: ArrayList<Triple<Int, String, String>>
    private lateinit var geoPredictionProbs: FloatArray

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBirdInfoBinding.inflate(layoutInflater)
        database = BirdDBHelper.getInstance(this)
        mContext = this
        setContentView(binding.root)
        binding.gps.setText(getString(R.string.latitude)+": --.-- / " + getString(R.string.longitude) + ": --.--" )
        LocationHelper.addListener(this)
        LocationHelper.requestLocation(applicationContext)
        GeoClassifier.addListener(this)
        geoPredictionProbs = GeoClassifier.getGeoProbs()
            ?: FloatArray(labelList.size) { 1f }
        binding.bottomAppBar.setOnApplyWindowInsetsListener(null)
        binding.bottomNavigationView.setOnApplyWindowInsetsListener(null)
        //Set aspect ratio for webview and icon
        val width = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowMetrics = windowManager.currentWindowMetrics
            windowMetrics.bounds.width()
        } else {
            val displayMetrics = DisplayMetrics()
            windowManager.defaultDisplay.getMetrics(displayMetrics)
            displayMetrics.widthPixels
        }
        val paramsWebview: ViewGroup.LayoutParams = binding.webview.getLayoutParams() as ViewGroup.LayoutParams
        paramsWebview.height = (width / 1.5f).toInt()
        val paramsIcon: ViewGroup.LayoutParams = binding.icon.getLayoutParams() as ViewGroup.LayoutParams
        paramsIcon.height = (width / 1.5f).toInt()

        binding.webview.setWebViewClient(object : BNWebViewClient(this) {})
        binding.webview.settings.setDomStorageEnabled(true)
        binding.webview.settings.setJavaScriptEnabled(true)
        binding.webview.settings.setBuiltInZoomControls(true)
        binding.webview.settings.setDisplayZoomControls(false)
        binding.webview.settings.setUseWideViewPort(true)
        binding.webview.setInitialScale(1)

        val linearLayoutManager = LinearLayoutManager(this)
        binding.recyclerObservations.setLayoutManager(linearLayoutManager)

        binding.bottomNavigationView.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.action_mic -> {
                    intent = Intent(this, MainActivity::class.java)
                    startActivity(intent)
                }
                R.id.action_view -> {
                    intent = Intent(this, ViewActivity::class.java)
                    startActivity(intent)
                }
                R.id.action_settings -> {
                    intent = Intent(this, SettingsActivity::class.java)
                    startActivity(intent)
                }
            }
            true
        }
        labelList = LabelFactory.commonLabels
        labelSciList = LabelFactory.scientificLabels
        eBirdList = LabelFactory.eBirdCodes
        filterAllBirdsList("")

    }

    override fun onResume() {
        super.onResume()

        adapter = RecyclerOverviewListAdapterBirdInfo(applicationContext, allBirdsList)
        binding.recyclerObservations.setAdapter(adapter)
        binding.recyclerObservations.setFocusable(false)
        binding.recyclerObservations.addOnItemTouchListener(
            RecyclerItemClickListener(baseContext, binding.recyclerObservations, object : RecyclerItemClickListener.OnItemClickListener {
                override fun onItemClick(view: View?, position: Int) {
                    val url = if ( !eBirdList[adapter.getSpeciesID(position)].startsWith("t-")) {
                        "https://birdnet.cornell.edu/taxonomy/api/image/" + eBirdList[adapter.getSpeciesID(position)]
                    } else {
                        "about:blank"
                    }
                    if (url == "about:blank"){
                        binding.webview.setVisibility(View.GONE)
                        binding.webview.loadUrl(url)
                        binding.icon.setVisibility(View.VISIBLE)
                        binding.webviewUrl.setText("")
                        binding.webviewUrl.setVisibility(View.GONE)
                        binding.webviewName.setText("")
                        binding.webviewName.setVisibility(View.GONE)
                        binding.webviewLatinname.setText("")
                        binding.webviewLatinname.setVisibility(View.GONE)
                        binding.webviewReload.setVisibility(View.GONE)
                        binding.webviewEbird.setVisibility(View.GONE)
                    } else {
                        if (binding.webviewUrl.toString() != url) {
                            binding.webview.setVisibility(View.INVISIBLE)
                            binding.webview.settings.setCacheMode(WebSettings.LOAD_CACHE_ELSE_NETWORK)
                            binding.webview.loadUrl("javascript:document.open();document.close();") //clear view
                            binding.webview.loadUrl(url)
                            binding.webviewUrl.setText(url)
                            binding.webviewUrl.setVisibility(View.VISIBLE)
                            binding.webviewName.setText(labelList[adapter.getSpeciesID(position)])
                            binding.webviewName.setVisibility(View.VISIBLE)
                            binding.webviewLatinname.setText(labelSciList[adapter.getSpeciesID(position)])
                            binding.webviewLatinname.setVisibility(View.VISIBLE)
                            binding.webviewReload.setVisibility(View.VISIBLE)
                            binding.webviewEbird.setVisibility(View.VISIBLE)
                            binding.webviewEbird.setTag(position)
                            binding.icon.setVisibility(View.GONE)
                        }
                    }
                }

                override fun onLongItemClick(view: View?, position: Int) {}
            })
        )
        binding.searchEdit.doOnTextChanged { text, start, before, count ->
            filterAllBirdsList(text)
            adapter.updateBirdList(allBirdsList)
        }
        binding.geofilter.setOnCheckedChangeListener { button, bool ->
            filterAllBirdsList("")
            adapter.updateBirdList(allBirdsList)
            binding.searchEdit.setText("")
        }
    }

    private fun filterAllBirdsList(text: CharSequence?) {
        allBirdsList = labelList
            .zip(labelSciList)
            .mapIndexed { index, (common, scientific) ->
                Triple(index, scientific, common)
            }.filter {
                it.second.contains(
                    text.toString(),
                    ignoreCase = true
                ) || it.third.contains(
                    text.toString(),
                    ignoreCase = true
                )
            } // Add the filter here
            .sortedBy { it.third }  // sort by common name
            .distinctBy { it.second }  //remove duplicates
            .filter { if (!binding.geofilter.isChecked) true
                      else (geoPredictionProbs[it.first] > 0f)} //apply geofilter
            .toCollection(ArrayList())

        binding.numSpecies.setText(allBirdsList.size.toString())
    }

    companion object {

    }

    fun reload(view: View) {
        binding.webview.settings.setCacheMode(WebSettings.LOAD_DEFAULT)
        binding.webview.loadUrl(binding.webviewUrl.text.toString())
    }


    fun ebird(view: View) {
        val position = binding.webviewEbird.tag as Int
        val id = adapter.getSpeciesID(position)
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://ebird.org/species/"+eBirdList[id])))
    }

    override fun onUpdateGeo(probabilities: FloatArray) {
        geoPredictionProbs = probabilities
    }

    override fun onUpdateLocation(location: Location?) {
        val lat = location!!.latitude.toFloat()
        val lon = location!!.longitude.toFloat()
        binding.gps.setText(getString(R.string.latitude)+": " + (round(lat*100.0)/100.0).toString() + " / " + getString(R.string.longitude) + ": " + (round(lon*100.0)/100).toString())
        binding.geofilter.visibility = View.VISIBLE
    }

}
