package com.example.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.wortise.ads.AdError
import com.wortise.ads.RevenueData
import com.wortise.ads.WortiseSdk
import com.wortise.ads.consent.ConsentManager
import com.wortise.ads.interstitial.InterstitialAd
import java.lang.ref.WeakReference

object WortiseAdManager {

    private const val TAG = "WortiseAdManager"
    const val WORTISE_APP_ID = "e349b51f-7675-4bfd-8cd8-39b6ad287808"
    const val INTERSTITIAL_AD_UNIT_ID = "ae68e2ba-35a4-4a48-8720-6f434adcf760"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isSdkInitialized = false
    private var isInitializing = false
    private var isLoadingAd = false
    private var retryCount = 0

    private var activityRef: WeakReference<Activity>? = null
    private var interstitialAd: InterstitialAd? = null

    private val retryRunnable = Runnable {
        val activity = activityRef?.get()
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            loadInterstitialInternal(activity)
        }
    }

    fun initialize(context: Context) {
        if (isSdkInitialized || isInitializing) return
        isInitializing = true
        try {
            WortiseSdk.initialize(context.applicationContext, WORTISE_APP_ID) {
                mainHandler.post {
                    isSdkInitialized = true
                    isInitializing = false
                    Log.d(TAG, "Wortise SDK initialized")
                    activityRef?.get()?.let { activity ->
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            requestConsentAndLoad(activity)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            isInitializing = false
            Log.w(TAG, "Failed to initialize Wortise SDK", t)
        }
    }

    fun attachActivity(activity: Activity) {
        activityRef = WeakReference(activity)
        if (!isSdkInitialized && !isInitializing) {
            initialize(activity.applicationContext)
        }
        if (isSdkInitialized || WortiseSdk.isInitialized) {
            isSdkInitialized = true
            requestConsentAndLoad(activity)
        }
    }

    fun detachActivity(activity: Activity) {
        if (activityRef?.get() === activity) {
            mainHandler.removeCallbacks(retryRunnable)
            try {
                interstitialAd?.destroy()
            } catch (t: Throwable) {
                Log.w(TAG, "Error destroying InterstitialAd", t)
            }
            interstitialAd = null
            isLoadingAd = false
            activityRef = null
        }
    }

    fun showInterstitialIfAvailable(activity: Activity): Boolean {
        val ad = interstitialAd
        if (ad != null && ad.isAvailable) {
            return try {
                ad.showAd(activity)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to show interstitial ad", t)
                loadInterstitialInternal(activity)
                false
            }
        }
        if (isSdkInitialized || WortiseSdk.isInitialized) {
            isSdkInitialized = true
            loadInterstitialInternal(activity)
        } else {
            initialize(activity.applicationContext)
        }
        return false
    }

    private fun requestConsentAndLoad(activity: Activity) {
        try {
            ConsentManager.requestIfRequired(activity) {
                mainHandler.post {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        loadInterstitialInternal(activity)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ConsentManager request failed, loading ad directly", t)
            loadInterstitialInternal(activity)
        }
    }

    private fun loadInterstitialInternal(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return

        val existing = interstitialAd
        if (existing != null && (existing.isAvailable || isLoadingAd)) {
            return
        }

        val ad = existing ?: createInterstitialAd(activity).also { interstitialAd = it }
        isLoadingAd = true
        try {
            ad.loadAd()
        } catch (t: Throwable) {
            isLoadingAd = false
            Log.w(TAG, "Error loading interstitial ad", t)
        }
    }

    private fun createInterstitialAd(activity: Activity): InterstitialAd {
        return InterstitialAd(activity, INTERSTITIAL_AD_UNIT_ID).apply {
            listener = object : InterstitialAd.Listener {
                override fun onInterstitialLoaded(ad: InterstitialAd) {
                    isLoadingAd = false
                    retryCount = 0
                    Log.d(TAG, "Interstitial ad loaded")
                }

                override fun onInterstitialFailedToLoad(ad: InterstitialAd, error: AdError) {
                    isLoadingAd = false
                    Log.w(TAG, "Interstitial ad failed to load: $error")
                    if (retryCount < 3) {
                        retryCount++
                        val delayMs = 5_000L * retryCount
                        mainHandler.removeCallbacks(retryRunnable)
                        mainHandler.postDelayed(retryRunnable, delayMs)
                    }
                }

                override fun onInterstitialShown(ad: InterstitialAd) {
                    Log.d(TAG, "Interstitial ad shown")
                }

                override fun onInterstitialFailedToShow(ad: InterstitialAd, error: AdError) {
                    Log.w(TAG, "Interstitial ad failed to show: $error")
                    activityRef?.get()?.let { act -> loadInterstitialInternal(act) }
                }

                override fun onInterstitialDismissed(ad: InterstitialAd) {
                    Log.d(TAG, "Interstitial ad dismissed, preloading next")
                    activityRef?.get()?.let { act -> loadInterstitialInternal(act) }
                }

                override fun onInterstitialClicked(ad: InterstitialAd) {
                    Log.d(TAG, "Interstitial ad clicked")
                }

                override fun onInterstitialImpression(ad: InterstitialAd) {
                    Log.d(TAG, "Interstitial ad impression recorded")
                }

                override fun onInterstitialRevenuePaid(ad: InterstitialAd, data: RevenueData) {
                    Log.d(TAG, "Interstitial revenue paid")
                }
            }
        }
    }
}
