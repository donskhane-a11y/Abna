package com.example.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import com.wortise.ads.AdError
import com.wortise.ads.AdSettings
import com.wortise.ads.RevenueData
import com.wortise.ads.WortiseSdk
import com.wortise.ads.appopen.AppOpenAd
import com.wortise.ads.consent.ConsentManager
import com.wortise.ads.interstitial.InterstitialAd
import java.lang.ref.WeakReference

object WortiseAdManager {

    private const val TAG = "WortiseAdManager"

    const val WORTISE_APP_ID = "f2a455f2-ee1b-4117-823b-49958125e7cf"
    const val INTERSTITIAL_AD_UNIT_ID = "f39a4d97-cd33-4228-8603-1a7abd56d9d9"
    const val APP_OPEN_AD_UNIT_ID = "5ab3e4f0-d702-482f-bdd9-08c450cf555c"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isSdkInitialized = false
    private var isInitializing = false
    private var isConsentHandled = false

    private var isLoadingInterstitial = false
    private var interstitialRetryCount = 0

    private var isLoadingAppOpen = false
    private var hasAttemptedFirstOpenAd = false
    private var hasShownFirstOpenAd = false
    private var pendingFirstOpenAd = false
    private var isShowingFullscreenAd = false

    private var activityRef: WeakReference<Activity>? = null
    private var interstitialAd: InterstitialAd? = null
    private var appOpenAd: AppOpenAd? = null

    private val retryRunnable = Runnable {
        val activity = activityRef?.get()
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            loadInterstitialInternal(activity)
        }
    }

    fun initialize(context: Context) {
        if (WortiseSdk.isInitialized) {
            isSdkInitialized = true
            isInitializing = false
            return
        }
        if (isSdkInitialized || isInitializing) return
        isInitializing = true
        try {
            AdSettings.testEnabled = false
            WortiseSdk.initialize(context.applicationContext, WORTISE_APP_ID) {
                mainHandler.post {
                    isSdkInitialized = true
                    isInitializing = false
                    Log.d(TAG, "Wortise SDK initialized")
                    activityRef?.get()?.let { activity ->
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            requestConsentAndLoadAds(activity)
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
        if (!isSdkInitialized && !isInitializing && !WortiseSdk.isInitialized) {
            initialize(activity.applicationContext)
        }
        if (isSdkInitialized || WortiseSdk.isInitialized) {
            isSdkInitialized = true
            isInitializing = false
            requestConsentAndLoadAds(activity)
        }
    }

    fun onActivityStarted(activity: Activity) {
        activityRef = WeakReference(activity)
        if (pendingFirstOpenAd && !hasShownFirstOpenAd && !isShowingFullscreenAd) {
            showAppOpenIfAvailable(activity)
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
            try {
                appOpenAd?.destroy()
            } catch (t: Throwable) {
                Log.w(TAG, "Error destroying AppOpenAd", t)
            }
            interstitialAd = null
            appOpenAd = null
            isLoadingInterstitial = false
            isLoadingAppOpen = false
            isShowingFullscreenAd = false
            activityRef = null
        }
    }

    fun showInterstitialIfAvailable(activity: Activity): Boolean {
        if (isShowingFullscreenAd) return false

        val ad = interstitialAd
        if (ad != null && ad.isAvailable) {
            return try {
                isShowingFullscreenAd = true
                ad.showAd(activity)
                true
            } catch (t: Throwable) {
                isShowingFullscreenAd = false
                Log.w(TAG, "Failed to show interstitial ad", t)
                destroyInterstitialAd()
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

    private fun requestConsentAndLoadAds(activity: Activity) {
        if (isConsentHandled) {
            loadInitialAds(activity)
            return
        }
        try {
            ConsentManager.requestIfRequired(activity) {
                mainHandler.post {
                    isConsentHandled = true
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        loadInitialAds(activity)
                    }
                }
            }
        } catch (t: Throwable) {
            isConsentHandled = true
            Log.w(TAG, "ConsentManager request failed, loading ads directly", t)
            loadInitialAds(activity)
        }
    }

    private fun loadInitialAds(activity: Activity) {
        if (!hasAttemptedFirstOpenAd && !hasShownFirstOpenAd) {
            loadAppOpenInternal(activity)
        }
        loadInterstitialInternal(activity)
    }

    private fun loadAppOpenInternal(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (hasShownFirstOpenAd || isLoadingAppOpen) return

        val existing = appOpenAd
        if (existing != null && existing.isAvailable) {
            showAppOpenIfAvailable(activity)
            return
        }

        hasAttemptedFirstOpenAd = true
        isLoadingAppOpen = true
        val ad = existing ?: createAppOpenAd(activity).also { appOpenAd = it }
        try {
            ad.loadAd()
        } catch (t: Throwable) {
            isLoadingAppOpen = false
            destroyAppOpenAd()
            Log.w(TAG, "Error loading App Open ad", t)
        }
    }

    private fun showAppOpenIfAvailable(activity: Activity): Boolean {
        if (hasShownFirstOpenAd || isShowingFullscreenAd) return false
        if (activity.isFinishing || activity.isDestroyed) return false

        val isStarted = (activity as? ComponentActivity)
            ?.lifecycle
            ?.currentState
            ?.isAtLeast(Lifecycle.State.STARTED) ?: true

        if (!isStarted) {
            pendingFirstOpenAd = true
            return false
        }

        val ad = appOpenAd ?: return false
        if (!ad.isAvailable) return false

        return try {
            pendingFirstOpenAd = false
            hasShownFirstOpenAd = true
            isShowingFullscreenAd = true
            ad.showAd(activity)
            true
        } catch (t: Throwable) {
            isShowingFullscreenAd = false
            Log.w(TAG, "Failed to show App Open ad", t)
            destroyAppOpenAd()
            false
        }
    }

    private fun createAppOpenAd(activity: Activity): AppOpenAd {
        return AppOpenAd(activity, APP_OPEN_AD_UNIT_ID).apply {
            autoReload = false
            listener = object : AppOpenAd.Listener {
                override fun onAppOpenLoaded(ad: AppOpenAd) {
                    isLoadingAppOpen = false
                    Log.d(TAG, "App Open ad loaded")
                    val act = activityRef?.get()
                    if (act != null && !hasShownFirstOpenAd) {
                        showAppOpenIfAvailable(act)
                    }
                }

                override fun onAppOpenFailedToLoad(ad: AppOpenAd, error: AdError) {
                    isLoadingAppOpen = false
                    Log.w(TAG, "App Open ad failed to load: $error")
                    destroyAppOpenAd()
                }

                override fun onAppOpenShown(ad: AppOpenAd) {
                    isShowingFullscreenAd = true
                    hasShownFirstOpenAd = true
                    Log.d(TAG, "App Open ad shown")
                }

                override fun onAppOpenFailedToShow(ad: AppOpenAd, error: AdError) {
                    isShowingFullscreenAd = false
                    Log.w(TAG, "App Open ad failed to show: $error")
                    destroyAppOpenAd()
                }

                override fun onAppOpenDismissed(ad: AppOpenAd) {
                    isShowingFullscreenAd = false
                    Log.d(TAG, "App Open ad dismissed")
                    destroyAppOpenAd()
                    activityRef?.get()?.let { act -> loadInterstitialInternal(act) }
                }

                override fun onAppOpenClicked(ad: AppOpenAd) {
                    Log.d(TAG, "App Open ad clicked")
                }

                override fun onAppOpenImpression(ad: AppOpenAd) {
                    Log.d(TAG, "App Open ad impression recorded")
                }

                override fun onAppOpenRevenuePaid(ad: AppOpenAd, data: RevenueData) {
                    Log.d(TAG, "App Open revenue paid")
                }
            }
        }
    }

    private fun loadInterstitialInternal(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return

        val existing = interstitialAd
        if (existing != null && (existing.isAvailable || isLoadingInterstitial)) {
            return
        }

        val ad = existing ?: createInterstitialAd(activity).also { interstitialAd = it }
        isLoadingInterstitial = true
        try {
            ad.loadAd()
        } catch (t: Throwable) {
            isLoadingInterstitial = false
            Log.w(TAG, "Error loading interstitial ad", t)
        }
    }

    private fun createInterstitialAd(activity: Activity): InterstitialAd {
        return InterstitialAd(activity, INTERSTITIAL_AD_UNIT_ID).apply {
            listener = object : InterstitialAd.Listener {
                override fun onInterstitialLoaded(ad: InterstitialAd) {
                    isLoadingInterstitial = false
                    interstitialRetryCount = 0
                    Log.d(TAG, "Interstitial ad loaded")
                }

                override fun onInterstitialFailedToLoad(ad: InterstitialAd, error: AdError) {
                    isLoadingInterstitial = false
                    Log.w(TAG, "Interstitial ad failed to load: $error")
                    if (interstitialRetryCount < 3) {
                        interstitialRetryCount++
                        val delayMs = 5_000L * interstitialRetryCount
                        mainHandler.removeCallbacks(retryRunnable)
                        mainHandler.postDelayed(retryRunnable, delayMs)
                    }
                }

                override fun onInterstitialShown(ad: InterstitialAd) {
                    isShowingFullscreenAd = true
                    Log.d(TAG, "Interstitial ad shown")
                }

                override fun onInterstitialFailedToShow(ad: InterstitialAd, error: AdError) {
                    isShowingFullscreenAd = false
                    isLoadingInterstitial = false
                    Log.w(TAG, "Interstitial ad failed to show: $error")
                    destroyInterstitialAd()
                    activityRef?.get()?.let { act -> loadInterstitialInternal(act) }
                }

                override fun onInterstitialDismissed(ad: InterstitialAd) {
                    isShowingFullscreenAd = false
                    isLoadingInterstitial = false
                    Log.d(TAG, "Interstitial ad dismissed, preloading next")
                    destroyInterstitialAd()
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

    private fun destroyInterstitialAd() {
        try {
            interstitialAd?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "Error destroying InterstitialAd", t)
        }
        interstitialAd = null
    }

    private fun destroyAppOpenAd() {
        try {
            appOpenAd?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "Error destroying AppOpenAd", t)
        }
        appOpenAd = null
    }
}
