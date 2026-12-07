package com.mapconductor.arcgis

import com.arcgismaps.LoadStatus
import com.arcgismaps.geometry.Point
import com.arcgismaps.geometry.SpatialReference
import com.arcgismaps.mapping.Viewpoint
import com.arcgismaps.mapping.ViewpointType
import com.arcgismaps.mapping.view.GraphicsOverlay
import com.mapconductor.arcgis.circle.ArcGISCircleOverlayController
import com.mapconductor.arcgis.groundimage.ArcGISGroundImageController
import com.mapconductor.arcgis.marker.ArcGISMarkerController
import com.mapconductor.arcgis.marker.ArcGISMarkerEventController
import com.mapconductor.arcgis.marker.ArcGISMarkerRenderer
import com.mapconductor.arcgis.polygon.ArcGISPolygonOverlayController
import com.mapconductor.arcgis.polyline.ArcGISPolylineOverlayController
import com.mapconductor.arcgis.raster.ArcGISRasterLayerController
import com.mapconductor.core.circle.CIRCLE_TILE_LAYER_ID
import com.mapconductor.core.circle.CircleState
import com.mapconductor.core.circle.CircleTiler
import com.mapconductor.core.circle.OnCircleEventHandler
import com.mapconductor.core.circle.circleTileRasterLayerState
import com.mapconductor.core.controller.BaseMapViewController
import com.mapconductor.core.features.GeoPoint
import com.mapconductor.core.features.GeoPointInterface
import com.mapconductor.core.features.GeoRectBounds
import com.mapconductor.core.groundimage.GroundImageState
import com.mapconductor.core.groundimage.OnGroundImageEventHandler
import com.mapconductor.core.map.CameraBearing
import com.mapconductor.core.map.CameraRestriction
import com.mapconductor.core.map.MapCameraPosition
import com.mapconductor.core.map.MapGesture
import com.mapconductor.core.map.MapPaddings
import com.mapconductor.core.map.MapPaddingsInterface
import com.mapconductor.core.map.MapUISettings
import com.mapconductor.core.map.MapUISettingsDiagnostics
import com.mapconductor.core.marker.MarkerEventControllerInterface
import com.mapconductor.core.marker.MarkerOverlayRendererInterface
import com.mapconductor.core.marker.MarkerState
import com.mapconductor.core.marker.OnMarkerEventHandler
import com.mapconductor.core.marker.StrategyMarkerController
import com.mapconductor.core.marker.dispatchGeoMarkerClick
import com.mapconductor.core.polygon.OnPolygonEventHandler
import com.mapconductor.core.polygon.POLYGON_TILE_LAYER_ID
import com.mapconductor.core.polygon.PolygonState
import com.mapconductor.core.polygon.PolygonTiler
import com.mapconductor.core.polygon.polygonTileRasterLayerState
import com.mapconductor.core.polyline.OnPolylineEventHandler
import com.mapconductor.core.polyline.POLYLINE_TILE_LAYER_ID
import com.mapconductor.core.polyline.PolylineState
import com.mapconductor.core.polyline.PolylineTiler
import com.mapconductor.core.polyline.polylineTileRasterLayerState
import com.mapconductor.core.projection.Earth
import com.mapconductor.core.raster.RasterLayerState
import com.mapconductor.core.spherical.Spherical
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ArcGISMapView2DController(
    override val holder: ArcGISMapView2DHolder,
    internal val markerController: ArcGISMarkerController,
    internal val polylineController: ArcGISPolylineOverlayController,
    internal val polygonController: ArcGISPolygonOverlayController,
    internal val circleController: ArcGISCircleOverlayController,
    internal val groundImageController: ArcGISGroundImageController,
    internal val rasterLayerController: ArcGISRasterLayerController,
    override val defaultCoroutine: CoroutineScope = CoroutineScope(Dispatchers.Default),
    override val mainCoroutine: CoroutineScope = CoroutineScope(Dispatchers.Main),
) : BaseMapViewController(),
    ArcGISMapViewControllerInterface {
    internal val markerEventControllers = mutableListOf<ArcGISMarkerEventController>()
    internal var activeDragController: ArcGISMarkerEventController? = null
    internal var markerClickListener: OnMarkerEventHandler? = null
    internal var markerDragStartListener: OnMarkerEventHandler? = null
    internal var markerDragListener: OnMarkerEventHandler? = null
    internal var markerDragEndListener: OnMarkerEventHandler? = null
    internal var markerAnimateStartListener: OnMarkerEventHandler? = null
    internal var markerAnimateEndListener: OnMarkerEventHandler? = null
    internal var cameraMoveEndJob: Job? = null

    // 直近に要求した論理カメラ位置。2D はカメラピッチを持てず tilt を擬似表現しているため、
    // カメラ状態の読み戻し時に元の tilt・位置・ズームを復元するヒントとして保持する
    // （android-for-tomtom / ios-for-arcgis と同方針）。
    internal var lastLogicalCameraPosition: MapCameraPosition? = null

    /**
     * 今カメラに付いているパディング（dp）。
     *
     * `MapView.setViewInsets` は使わない。傾きのエミュレーションでは内側の MapView が
     * 2 倍の大きさで回っているので、インセットが画面上のパディングと一致しないため。
     * 代わりに中心をずらして再現し（[CameraPaddingEmulation]）、読むときに元へ戻すために
     * ここで覚えておく。
     */
    internal var cameraPaddings: MapPaddingsInterface = MapPaddings.Zeros
    internal val cameraMoveEndDebounceMs = 180L
    internal var mapDesignType: ArcGISDesignTypeInterface = ArcGISDesign.Streets
    internal var mapDesignTypeChangeListener: ArcGISDesignTypeChangeHandler? = null

    /**
     * Collectors of the GeoView's event flows. The GeoView outlives this
     * controller as long as the Activity does (ArcGIS keeps its touch flows
     * on the lifecycle it was created with), and a suspended collector keeps
     * this controller -- with every overlay -- reachable from it. Cancelled in
     * [destroy]; mainCoroutine itself is not, since overlay teardown may still
     * post to it.
     *
     * Declared before init {}, which calls setupListeners().
     */
    private val listenerJobs = mutableListOf<Job>()

    init {
        holder.map.graphicsOverlays.clear()
        // 重なり順（下から）: ポリゴン < サークル < ポリライン < マーカー。
        // ラスターと GroundImage は operational layer で、GraphicsOverlay はすべてその上に描かれる。
        holder.map.graphicsOverlays.add(polygonController.renderer.polygonLayer)
        holder.map.graphicsOverlays.add(circleController.renderer.circleLayer)
        holder.map.graphicsOverlays.add(polylineController.renderer.polylineLayer)
        holder.map.graphicsOverlays.add((markerController.renderer as ArcGISMarkerRenderer).markerLayer)
        setupListeners()
        registerOverlayController(markerController)
        registerOverlayController(polygonController)
        registerOverlayController(polylineController)
        registerOverlayController(circleController)
        registerOverlayController(groundImageController)
        registerOverlayController(rasterLayerController)
        registerMarkerEventController(ArcGISMarkerEventController(markerController))

        markerController.setRasterLayerCallback { state ->
            if (state != null) {
                rasterLayerController.upsert(state)
            } else {
                rasterLayerController.rasterLayerManager
                    .allEntities()
                    .filter { it.state.id.startsWith("marker-tile-") }
                    .forEach { entity -> rasterLayerController.removeById(entity.state.id) }
            }
        }

        // Many polygons are drawn as raster tiles, shown through the same RasterLayer
        // controller as the marker tiles (upsert / removeById, never the app's layers).
        polygonController.tiler =
            PolygonTiler().apply {
                onTemplate = { template, tileSize ->
                    if (template != null) {
                        rasterLayerController.upsert(polygonTileRasterLayerState(template, tileSize))
                    } else {
                        rasterLayerController.removeById(POLYGON_TILE_LAYER_ID)
                    }
                }
            }

        // Many polylines too: the same raster layer path, in the polyline band.
        polylineController.tiler =
            PolylineTiler().apply {
                onTemplate = { template, tileSize ->
                    if (template != null) {
                        rasterLayerController.upsert(polylineTileRasterLayerState(template, tileSize))
                    } else {
                        rasterLayerController.removeById(POLYLINE_TILE_LAYER_ID)
                    }
                }
            }
        circleController.tiler =
            CircleTiler().apply {
                onTemplate = { template, tileSize ->
                    if (template != null) {
                        rasterLayerController.upsert(circleTileRasterLayerState(template, tileSize))
                    } else {
                        rasterLayerController.removeById(CIRCLE_TILE_LAYER_ID)
                    }
                }
            }
    }

    override fun moveCamera(position: MapCameraPosition) = handleMoveCamera(position)

    override fun animateCamera(
        position: MapCameraPosition,
        duration: Long,
    ) = handleAnimateCamera(position, duration)

    override fun fitBounds(
        bounds: GeoRectBounds,
        padding: Int,
    ) = handleFitBounds(bounds, padding)

    /**
     * マーカーのヒットテスト。クリックカスケードの先頭。
     *
     * ArcGIS は地図タップの座標からそのまま引けるので、コアの
     * [dispatchGeoMarkerClick] に委ねる（`clickable = false` の透過もそちら）。
     * 長押し（ドラッグ開始）だけは identifyGraphicsOverlay を使うので Gestures 側に残る。
     */
    override fun dispatchMarkerTap(position: GeoPointInterface): Boolean =
        markerEventControllers.dispatchGeoMarkerClick(position)

    // 拡張ファイル（Camera / Gestures）からは基底クラスの protected へ触れないため、
    // ここで internal の入口を用意しておく。
    internal fun cameraMoveStartHandler(): ((MapCameraPosition) -> Unit)? = cameraMoveStartCallback

    internal fun cameraMoveHandler(): ((MapCameraPosition) -> Unit)? = cameraMoveCallback

    internal fun needsCameraMoveEndWork(): Boolean = cameraMoveEndCallback != null || hasCameraRestriction()

    internal fun emitCameraMoveEnd(position: MapCameraPosition) {
        cameraMoveEndCallback?.invoke(position)
    }

    internal fun emitMapInitialized() {
        notifyMapInitialized()
    }

    internal suspend fun emitCameraPosition(position: MapCameraPosition) {
        notifyMapCameraPosition(position)
    }

    internal fun correctForCameraRestriction(current: MapCameraPosition): MapCameraPosition? =
        cameraRestrictionCorrection(current)

    fun setupListeners() {
        listenerJobs +=
            listOf(
                mainCoroutine.launch { holder.map.onSingleTapConfirmed.collect { onMapTap(it) } },
                defaultCoroutine.launch { holder.map.viewpointChanged.collect { onViewpointChange() } },
                defaultCoroutine.launch { holder.map.onInteractiveZooming.collect { invokeCameraMoveCallback() } },
                defaultCoroutine.launch { holder.map.onRotate.collect { invokeCameraMoveCallback() } },
                mainCoroutine.launch { holder.map.onLongPress.collect { onMapLongPress(it) } },
                mainCoroutine.launch { holder.map.onUp.collect { onMapUp(it) } },
                mainCoroutine.launch { holder.map.onPan.collect { onMapPan(it) } },
            )
    }

    override fun destroy() {
        listenerJobs.forEach { it.cancel() }
        listenerJobs.clear()
        super.destroy()
    }

    override fun hasMarker(state: MarkerState): Boolean = markerController.markerManager.hasEntity(state.id)

    override fun hasPolyline(state: PolylineState): Boolean = polylineController.polylineManager.hasEntity(state.id)

    override fun hasPolygon(state: PolygonState): Boolean = polygonController.polygonManager.hasEntity(state.id)

    override fun hasCircle(state: CircleState): Boolean = circleController.circleManager.hasEntity(state.id)

    override fun hasGroundImage(state: GroundImageState): Boolean =
        groundImageController.groundImageManager.hasEntity(state.id)

    override fun hasRasterLayer(state: RasterLayerState): Boolean =
        rasterLayerController.rasterLayerManager.hasEntity(state.id)

    /**
     * カメラの可動範囲を制限する。
     *
     * ズームは ArcGIS のネイティブなスケール制限（[com.arcgismaps.mapping.ArcGISMap.minScale] /
     * [com.arcgismaps.mapping.ArcGISMap.maxScale]）へ変換して適用する。ArcGIS の縮尺は分母（1:N）で
     * 表され、`minScale` が「最も引いた側」＝ N が大きい方、`maxScale` が「最も寄せた側」＝ N が
     * 小さい方に対応するため、統一ズームとは大小が逆になる（`minZoom → minScale` /
     * `maxZoom → maxScale`）。
     *
     * パン範囲（矩形）は ArcGIS に中心基準の制限 API が無いため、これまでどおりカメラ停止時の
     * クランプで制限する（[invokeCameraMoveEndCallback]）。
     *
     * 縮尺は投影座標系上の公称縮尺で緯度に依存しないため（[zoomToScale]）、`minScale` /
     * `maxScale` のような緯度に依らない定数へそのまま変換できる。
     */
    override fun setCameraRestriction(restriction: CameraRestriction?) {
        super<BaseMapViewController>.setCameraRestriction(restriction)
        // ビュー破棄後はネイティブアクセサが例外を投げるため runCatching で保護する
        // （このホルダの他アクセサと同じ扱い）。
        runCatching {
            holder.map.map?.let { arcGISMap ->
                arcGISMap.minScale = restriction?.minZoom?.let { zoomToScale(it) }
                arcGISMap.maxScale = restriction?.maxZoom?.let { zoomToScale(it) }
            }
        }
    }

    internal var appliedUISettings: MapUISettings = MapUISettings.Default

    /**
     * 3D（[ArcGISMapViewController]）と同じ実装。2D の `MapView` も同じ
     * `interactionOptions` を持つため、有効/無効の対応は完全に一致する。
     */
    override fun applyUISettings(settings: MapUISettings) {
        appliedUISettings = settings
        MapUISettingsDiagnostics.warnIfRequested(
            settings.tiltGesture,
            gesture = MapGesture.Tilt,
            provider = "ArcGIS",
            reason = "InteractionOptions has no separate tilt toggle",
        )
        // ビュー破棄後はネイティブアクセサが例外を投げるため runCatching で保護する。
        runCatching {
            with(holder.map) {
                interactionOptions.isPanEnabled = settings.scrollGesture
                interactionOptions.isRotateEnabled = settings.rotateGesture
                interactionOptions.isZoomEnabled = settings.zoomGesture
            }
        }
    }

    override suspend fun clearOverlays() {
        markerController.clear()
        groundImageController.clear()
        polylineController.clear()
        polygonController.clear()
        circleController.clear()
        rasterLayerController.clear()
        // 拡張モジュール（クラスタリングなど）が登録した Strategy のマーカーも消す。
        clearStrategyMarkerControllers()
    }

    @Deprecated("Use CircleState.onClick instead.")
    override fun setOnCircleClickListener(listener: OnCircleEventHandler?) {
        circleController.clickListener = listener
    }

    @Deprecated("Use GroundImageState.onClick instead.")
    override fun setOnGroundImageClickListener(listener: OnGroundImageEventHandler?) {
        groundImageController.clickListener = listener
    }

    /**
     * 2D の MapView はカメラピッチを持てないため、tilt < 0（上向き）は中心の前進と
     * ズーム補正で近似する（[ArcGIS2DTiltEmulation]）。tilt >= 0 は他プロバイダと同じく
     * 指定位置がそのまま画面中心に来る。
     */
    internal fun toViewpoint(position: MapCameraPosition): Viewpoint {
        val (shifted, zoom) = ArcGIS2DTiltEmulation.shiftedCamera(position)
        val center = centeredOnView(shifted, zoom, position.bearing)
        val point = GeoPoint.from(center).toPoint(SpatialReference.wgs84())
        return Viewpoint(
            center = point,
            scale = zoomToScale(zoom),
            // ArcGIS Maps SDK for Kotlin の Viewpoint.rotation は反時計回り、つまり
            // カメラの heading と同じ向きである（**JS の MapView.rotation とは逆**。
            // @arcgis/core の型定義は "due north is rotated 90 degrees, pointing to the
            // right side of the view" と書いており、そちらは rotation 系）。
            // 実機（TB520FU / Tilt ページ）で MapLibre と並べて確認した結果がこれ。
            rotation = CameraBearing.toNativeHeading(position.bearing),
        )
    }

    /**
     * ArcGIS は Viewpoint の中心をビューの中央ではなく、帰属表示バーを除いた領域の中央に描く
     * （TB520FU では 25.5px 上）。そのままでは position が画面中央に来ず、読み戻すと
     * 45m ほどずれていた。ずれを今の地図から測り、その分だけ中心を画面の上方向
     * （カメラの向き）へずらして、position が画面中央に来るようにする。
     */
    private fun centeredOnView(
        center: GeoPointInterface,
        zoom: Double,
        bearing: Double,
    ): GeoPointInterface {
        val offsetPx = viewpointCenterOffsetPx() ?: return center
        if (abs(offsetPx) < 0.5) return center
        val density = holder.mapView.resources.displayMetrics.density
        val metersPerDp =
            WEB_MERCATOR_CIRCUMFERENCE_METERS / (TILE_SIZE * 2.0.pow(zoom)) *
                cos(Math.toRadians(center.latitude))
        return Spherical.computeOffset(
            center,
            -offsetPx / density * metersPerDp,
            CameraBearing.toNativeHeading(bearing),
        )
    }

    /** Viewpoint の中心が内側の MapView の中央から縦に何 px ずれて描かれているか。上が負。 */
    private fun viewpointCenterOffsetPx(): Double? =
        runCatching {
            val height = holder.map.height
            if (height <= 0) return null
            val center =
                holder.map.getCurrentViewpoint(ViewpointType.CenterAndScale)?.targetGeometry as? Point
                    ?: return null
            val screen = holder.map.locationToScreen(center) ?: return null
            screen.y - height / 2.0
        }.getOrNull()

    @Deprecated("Use MarkerState.onDragStart instead.")
    override fun setOnMarkerDragStart(listener: OnMarkerEventHandler?) {
        markerDragStartListener = listener
        markerEventControllers.forEach { it.setDragStartListener(listener) }
    }

    @Deprecated("Use MarkerState.onDrag instead.")
    override fun setOnMarkerDrag(listener: OnMarkerEventHandler?) {
        markerDragListener = listener
        markerEventControllers.forEach { it.setDragListener(listener) }
    }

    @Deprecated("Use MarkerState.onDragEnd instead.")
    override fun setOnMarkerDragEnd(listener: OnMarkerEventHandler?) {
        markerDragEndListener = listener
        markerEventControllers.forEach { it.setDragEndListener(listener) }
    }

    @Deprecated("Use MarkerState.onAnimateStart instead.")
    override fun setOnMarkerAnimateStart(listener: OnMarkerEventHandler?) {
        markerAnimateStartListener = listener
        markerEventControllers.forEach { it.setAnimateStartListener(listener) }
    }

    @Deprecated("Use MarkerState.onAnimateEnd instead.")
    override fun setOnMarkerAnimateEnd(listener: OnMarkerEventHandler?) {
        markerAnimateEndListener = listener
        markerEventControllers.forEach { it.setAnimateEndListener(listener) }
    }

    @Deprecated("Use MarkerState.onClick instead.")
    override fun setOnMarkerClickListener(listener: OnMarkerEventHandler?) {
        markerClickListener = listener
        markerEventControllers.forEach { it.setClickListener(listener) }
    }

    @Deprecated("Use PolylineState.onClick instead.")
    override fun setOnPolylineClickListener(listener: OnPolylineEventHandler?) {
        polylineController.clickListener = listener
    }

    @Deprecated("Use PolygonState.onClick instead.")
    override fun setOnPolygonClickListener(listener: OnPolygonEventHandler?) {
        polygonController.clickListener = listener
    }

    override fun setMapDesignType(value: ArcGISDesignTypeInterface) {
        mapDesignType = value
        val map = holder.map.map ?: return
        map.setBasemap(ArcGISDesign.toBasemap(value))
        // A map that failed to load -- its basemap was out of reach -- gets
        // another go with the new basemap, or with none, which needs no
        // network at all.
        if (map.loadStatus.value is LoadStatus.FailedToLoad) {
            defaultCoroutine.launch {
                val result = map.retryLoad()
                Log
                    .d(
                        "ArcGISMapView2D",
                        "map reloaded with basemap=${value.getValue()}: ${result.isSuccess} ${result.exceptionOrNull()?.message ?: ""}",
                    )
            }
        }
    }

    override fun setMapDesignTypeChangeListener(listener: ArcGISDesignTypeChangeHandler) {
        mapDesignTypeChangeListener = listener
        listener(mapDesignType)
    }

    /**
     * 「マップの準備ができた」ことをコンポーズ側へ通知する。
     *
     * これまで ArcGIS は基底の [notifyMapInitialized]（sticky。リスナー未登録でも記録して後で
     * 配送する）を使わず、[onViewpointChange] で `mapInitializedCallback` を直接呼んでいた。
     * `MapViewBase` は `InitState.MapLoaded` になるまで `CollectAndRenderOverlays` を
     * コンポーズしないため、この 1 回きりのイベントを取り逃すとマーカー・ポリゴン・InfoBubble が
     * 一切描画されない。`viewpointChanged` は replay を持たないホットフローで、購読は
     * `setupListeners()` がコルーチンで非同期に始めるので、初期ビューポート確定がその購読より
     * 早いと通知が失われる。2D は初期ビューポートが即座に確定して以後動かないため、
     * 起動のたびにマーカーが出たり出なかったりする形で表面化した。
     *
     * そこでレイアウト確定後に呼び出し側から明示的に通知する。基底の実装が sticky かつ
     * 一度しか配送しないので、[onViewpointChange] 側と重なっても二重通知にはならない。
     * Compose の状態を書き換えるためメインディスパッチャで呼ぶ。
     */
    fun markMapInitialized() {
        mainCoroutine.launch { notifyMapInitialized() }
    }

    fun sendInitialCameraUpdate() {
        defaultCoroutine.launch {
            if (holder.map.width <= 0 || holder.map.height <= 0) return@launch
            getMapCameraPosition()?.let { notifyMapCameraPosition(it) }
        }
    }

    internal fun registerMarkerEventController(controller: ArcGISMarkerEventController) {
        if (markerEventControllers.contains(controller)) return
        markerEventControllers.add(controller)
        controller.setClickListener(markerClickListener)
        controller.setDragStartListener(markerDragStartListener)
        controller.setDragListener(markerDragListener)
        controller.setDragEndListener(markerDragEndListener)
        controller.setAnimateStartListener(markerAnimateStartListener)
        controller.setAnimateEndListener(markerAnimateEndListener)
    }

    fun createMarkerRenderer(): MarkerOverlayRendererInterface<ArcGISActualMarker> {
        val markerLayer = GraphicsOverlay()
        registerMarkerOverlayLayer(markerLayer)
        return ArcGISMarkerRenderer(
            markerLayer = markerLayer,
            holder = holder,
        )
    }

    fun createMarkerEventController(
        controller: StrategyMarkerController<ArcGISActualMarker>,
    ): MarkerEventControllerInterface<ArcGISActualMarker> = ArcGISMarkerEventController(controller)

    fun registerMarkerEventController(controller: MarkerEventControllerInterface<ArcGISActualMarker>) {
        val typed = controller as? ArcGISMarkerEventController ?: return
        registerMarkerEventController(typed)
    }

    internal fun registerMarkerOverlayLayer(layer: GraphicsOverlay) {
        if (holder.map.graphicsOverlays.contains(layer)) return
        holder.map.graphicsOverlays.add(layer)
    }

    /**
     * 統一ズーム（Google 準拠）→ ArcGIS の縮尺分母。
     *
     * ArcGIS が扱う縮尺は Web メルカトルの **投影座標系上** の縮尺（公称縮尺）で、緯度による
     * 補正は含まない。Google のズームも同じく投影座標系（256px タイルで世界一周）で定義されて
     * いるため、両者は緯度に依存しない 1 対 1 の対応になる。
     *
     * 以前はここに `cos(latitude)` を掛けて「地表の実距離」に直していたため、高緯度ほど縮尺が
     * 小さく（＝寄りすぎに）なっていた。緯度 65 度で Google Maps 比 2.4 倍ほど拡大されており、
     * 同じ `MapCameraPosition` を渡しても表示範囲が一致しなかった。
     */
    private fun zoomToScale(zoom: Double): Double {
        val resolution = WEB_MERCATOR_CIRCUMFERENCE_METERS / (TILE_SIZE * 2.0.pow(zoom))
        return resolution * PIXELS_PER_METER_AT_96_DPI
    }

    /** [zoomToScale] の逆変換。 */
    internal fun scaleToZoom(scale: Double): Double {
        val resolution = scale / PIXELS_PER_METER_AT_96_DPI
        return ln(WEB_MERCATOR_CIRCUMFERENCE_METERS / (TILE_SIZE * resolution)) / ln(2.0)
    }

    companion object {
        private const val WEB_MERCATOR_CIRCUMFERENCE_METERS = Earth.CIRCUMFERENCE_METERS
        private const val TILE_SIZE = 256.0

        /** 96 DPI（ESRI が縮尺計算に用いる標準値）における 1 メートルあたりのピクセル数。 */
        private const val PIXELS_PER_METER_AT_96_DPI = 96.0 / 0.0254
    }
}
