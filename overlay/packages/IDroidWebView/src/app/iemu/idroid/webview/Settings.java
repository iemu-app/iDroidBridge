// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

/**
 * A WebView's settings. JavaScript, the user agent and whether pages open
 * windows reach the device's web view (`webview.settings`), as do zooming,
 * text zoom and media playback without a gesture (`webview.options`); the
 * others keep what the application set, which it reads back.
 */
final class Settings extends BaseSettings {
    private final Runnable mChanged;
    private final Runnable mOptionsChanged;
    private boolean mGeolocation = true;
    private boolean mJavaScript;
    private String mUserAgent;
    private boolean mDomStorage;
    private boolean mDatabase;
    private boolean mLoadWithOverview;
    private boolean mWideViewport;
    private boolean mSupportZoom = true;
    private boolean mBuiltInZoom;
    private boolean mDisplayZoomControls = true;
    private boolean mFileAccess;
    private boolean mContentAccess = true;
    private boolean mLoadsImages = true;
    private boolean mBlockNetworkImage;
    private boolean mBlockNetworkLoads;
    private boolean mMediaGesture = true;
    private boolean mMultipleWindows;
    private boolean mJavaScriptOpensWindows;
    private boolean mSaveForm = true;
    private int mTextZoom = 100;
    private int mCacheMode = LOAD_DEFAULT;
    private int mMixedContent = MIXED_CONTENT_NEVER_ALLOW;
    private int mMinimumFontSize = 8;
    private int mMinimumLogicalFontSize = 8;
    private int mDefaultFontSize = 16;
    private int mDefaultFixedFontSize = 13;
    private int mForceDark = FORCE_DARK_AUTO;
    private boolean mAlgorithmicDarkening;
    private String mDefaultEncoding = "UTF-8";
    private String mStandardFont = "sans-serif";
    private String mFixedFont = "monospace";
    private String mSansSerifFont = "sans-serif";
    private String mSerifFont = "serif";
    private String mCursiveFont = "cursive";
    private String mFantasyFont = "fantasy";
    private LayoutAlgorithm mLayoutAlgorithm = LayoutAlgorithm.NARROW_COLUMNS;
    private ZoomDensity mDefaultZoom = ZoomDensity.MEDIUM;
    private PluginState mPluginState = PluginState.OFF;

    /**
     * `changed` runs when a setting of `webview.settings` changes, and
     * `optionsChanged` when one of `webview.options` does.
     */
    Settings(Runnable changed, Runnable optionsChanged) {
        mChanged = changed;
        mOptionsChanged = optionsChanged;
    }

    /** Whether pages may ask for the position (setGeolocationEnabled, which has no getter). */
    boolean geolocation() {
        return mGeolocation;
    }

    /** Whether the person may pinch the page: Android zooms only with both settings on. */
    boolean pinchZoom() {
        return mSupportZoom && mBuiltInZoom;
    }

    @Override
    public void setGeolocationEnabled(boolean flag) {
        mGeolocation = flag;
    }

    boolean javaScript() {
        return mJavaScript;
    }

    /** The agent the application set, or null for the device's own. */
    String userAgentOverride() {
        return mUserAgent;
    }

    @Override
    public void setJavaScriptEnabled(boolean flag) {
        if (mJavaScript == flag) return;
        mJavaScript = flag;
        mChanged.run();
    }

    @Override
    public boolean getJavaScriptEnabled() {
        return mJavaScript;
    }

    @Override
    public void setUserAgentString(String ua) {
        String agent = ua == null || ua.isEmpty() ? null : ua;
        if (agent == null ? mUserAgent == null : agent.equals(mUserAgent)) return;
        mUserAgent = agent;
        mChanged.run();
    }

    @Override
    public String getUserAgentString() {
        return mUserAgent != null ? mUserAgent : Factory.DEFAULT_USER_AGENT;
    }

    @Override
    public void setUserAgent(int ua) {}

    @Override
    public int getUserAgent() {
        return 0;
    }

    @Override public void setDomStorageEnabled(boolean flag) { mDomStorage = flag; }
    @Override public boolean getDomStorageEnabled() { return mDomStorage; }
    @Override public void setDatabaseEnabled(boolean flag) { mDatabase = flag; }
    @Override public boolean getDatabaseEnabled() { return mDatabase; }
    @Override public void setLoadWithOverviewMode(boolean overview) { mLoadWithOverview = overview; }
    @Override public boolean getLoadWithOverviewMode() { return mLoadWithOverview; }
    @Override public void setUseWideViewPort(boolean use) { mWideViewport = use; }
    @Override public boolean getUseWideViewPort() { return mWideViewport; }
    @Override public void setSupportZoom(boolean support) {
        if (mSupportZoom == support) return;
        mSupportZoom = support;
        mOptionsChanged.run();
    }
    @Override public boolean supportZoom() { return mSupportZoom; }
    @Override public void setBuiltInZoomControls(boolean enabled) {
        if (mBuiltInZoom == enabled) return;
        mBuiltInZoom = enabled;
        mOptionsChanged.run();
    }
    @Override public boolean getBuiltInZoomControls() { return mBuiltInZoom; }
    @Override public void setDisplayZoomControls(boolean enabled) { mDisplayZoomControls = enabled; }
    @Override public boolean getDisplayZoomControls() { return mDisplayZoomControls; }
    @Override public void setAllowFileAccess(boolean allow) { mFileAccess = allow; }
    @Override public boolean getAllowFileAccess() { return mFileAccess; }
    @Override public void setAllowContentAccess(boolean allow) { mContentAccess = allow; }
    @Override public boolean getAllowContentAccess() { return mContentAccess; }
    @Override public void setLoadsImagesAutomatically(boolean flag) { mLoadsImages = flag; }
    @Override public boolean getLoadsImagesAutomatically() { return mLoadsImages; }
    @Override public void setBlockNetworkImage(boolean flag) { mBlockNetworkImage = flag; }
    @Override public boolean getBlockNetworkImage() { return mBlockNetworkImage; }
    @Override public void setBlockNetworkLoads(boolean flag) { mBlockNetworkLoads = flag; }
    @Override public boolean getBlockNetworkLoads() { return mBlockNetworkLoads; }
    @Override public void setMediaPlaybackRequiresUserGesture(boolean require) {
        if (mMediaGesture == require) return;
        mMediaGesture = require;
        mOptionsChanged.run();
    }
    @Override public boolean getMediaPlaybackRequiresUserGesture() { return mMediaGesture; }
    @Override public void setSupportMultipleWindows(boolean support) {
        if (mMultipleWindows == support) return;
        mMultipleWindows = support;
        mChanged.run();
    }
    @Override public boolean supportMultipleWindows() { return mMultipleWindows; }
    @Override public void setJavaScriptCanOpenWindowsAutomatically(boolean flag) {
        if (mJavaScriptOpensWindows == flag) return;
        mJavaScriptOpensWindows = flag;
        mChanged.run();
    }
    @Override public boolean getJavaScriptCanOpenWindowsAutomatically() { return mJavaScriptOpensWindows; }
    @Override public void setSaveFormData(boolean save) { mSaveForm = save; }
    @Override public boolean getSaveFormData() { return mSaveForm; }
    @Override public void setTextZoom(int textZoom) {
        if (mTextZoom == textZoom) return;
        mTextZoom = textZoom;
        mOptionsChanged.run();
    }
    @Override public int getTextZoom() { return mTextZoom; }
    @Override public void setCacheMode(int mode) { mCacheMode = mode; }
    @Override public int getCacheMode() { return mCacheMode; }
    @Override public void setMixedContentMode(int mode) { mMixedContent = mode; }
    @Override public int getMixedContentMode() { return mMixedContent; }
    @Override public void setMinimumFontSize(int size) { mMinimumFontSize = size; }
    @Override public int getMinimumFontSize() { return mMinimumFontSize; }
    @Override public void setMinimumLogicalFontSize(int size) { mMinimumLogicalFontSize = size; }
    @Override public int getMinimumLogicalFontSize() { return mMinimumLogicalFontSize; }
    @Override public void setDefaultFontSize(int size) { mDefaultFontSize = size; }
    @Override public int getDefaultFontSize() { return mDefaultFontSize; }
    @Override public void setDefaultFixedFontSize(int size) { mDefaultFixedFontSize = size; }
    @Override public int getDefaultFixedFontSize() { return mDefaultFixedFontSize; }
    @Override public void setForceDark(int forceDark) { mForceDark = forceDark; }
    @Override public int getForceDark() { return mForceDark; }
    @Override public void setAlgorithmicDarkeningAllowed(boolean allow) { mAlgorithmicDarkening = allow; }
    @Override public boolean isAlgorithmicDarkeningAllowed() { return mAlgorithmicDarkening; }
    @Override public void setDefaultTextEncodingName(String encoding) { mDefaultEncoding = encoding; }
    @Override public String getDefaultTextEncodingName() { return mDefaultEncoding; }
    @Override public void setStandardFontFamily(String font) { mStandardFont = font; }
    @Override public String getStandardFontFamily() { return mStandardFont; }
    @Override public void setFixedFontFamily(String font) { mFixedFont = font; }
    @Override public String getFixedFontFamily() { return mFixedFont; }
    @Override public void setSansSerifFontFamily(String font) { mSansSerifFont = font; }
    @Override public String getSansSerifFontFamily() { return mSansSerifFont; }
    @Override public void setSerifFontFamily(String font) { mSerifFont = font; }
    @Override public String getSerifFontFamily() { return mSerifFont; }
    @Override public void setCursiveFontFamily(String font) { mCursiveFont = font; }
    @Override public String getCursiveFontFamily() { return mCursiveFont; }
    @Override public void setFantasyFontFamily(String font) { mFantasyFont = font; }
    @Override public String getFantasyFontFamily() { return mFantasyFont; }
    @Override public void setLayoutAlgorithm(LayoutAlgorithm l) { mLayoutAlgorithm = l; }
    @Override public LayoutAlgorithm getLayoutAlgorithm() { return mLayoutAlgorithm; }
    @Override public void setDefaultZoom(ZoomDensity zoom) { mDefaultZoom = zoom; }
    @Override public ZoomDensity getDefaultZoom() { return mDefaultZoom; }
    @Override public void setPluginState(PluginState state) { mPluginState = state; }
    @Override public PluginState getPluginState() { return mPluginState; }
}
