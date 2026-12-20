package pl.familylocator.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.firebase.firestore.FirebaseFirestore
import android.location.Geocoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker as OsmMarker
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.Polyline as OsmPolyline
import android.graphics.Color as AndroidColor
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Locale
import pl.familylocator.shared.ChildAccount
import pl.familylocator.shared.LocationPoint
import pl.familylocator.shared.PlaceFlag
import pl.familylocator.shared.SafetyEvent

private enum class Tab { CURRENT, HISTORY, PLACES, SETTINGS }

@Composable
fun ParentApp(viewModel: ParentViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var tab by remember { mutableStateOf(Tab.CURRENT) }
    var monitorSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var monitorStatus by rememberSaveable { mutableStateOf("IDLE") }
    var routeDetail by remember { mutableStateOf<List<LocationPoint>?>(null) }
    val appContext = LocalContext.current

    fun startMonitor() {
        if (state.selectedChildUid == null) return
        val outputRoute = appContext
            .getSharedPreferences(
                AudioMonitorService.OUTPUT_ROUTE_PREFERENCES,
                android.content.Context.MODE_PRIVATE
            )
            .getString(AudioMonitorService.OUTPUT_ROUTE_KEY, AudioMonitorService.OUTPUT_ROUTE_AUTO)
            ?: AudioMonitorService.OUTPUT_ROUTE_AUTO
        viewModel.startAudioMonitor { sessionId ->
            monitorSessionId = sessionId
            monitorStatus = pl.familylocator.shared.AudioMonitorProtocol.STATUS_REQUESTED
            androidx.core.content.ContextCompat.startForegroundService(
                appContext,
                android.content.Intent(appContext, AudioMonitorService::class.java).apply {
                    action = AudioMonitorService.ACTION_START
                    putExtra(AudioMonitorService.EXTRA_FAMILY_ID, state.familyId)
                    putExtra(AudioMonitorService.EXTRA_SESSION_ID, sessionId)
                    putExtra(AudioMonitorService.EXTRA_OUTPUT_ROUTE, outputRoute)
                }
            )
        }
    }

    fun stopMonitor() {
        monitorSessionId?.let { sessionId ->
            viewModel.stopAudioMonitor(sessionId)
            appContext.startService(
                android.content.Intent(appContext, AudioMonitorService::class.java)
                    .setAction(AudioMonitorService.ACTION_STOP)
            )
            monitorSessionId = null
            monitorStatus = "IDLE"
        }
    }

    DisposableEffect(state.familyId, monitorSessionId) {
        val familyId = state.familyId
        val sessionId = monitorSessionId
        if (familyId.isNullOrBlank() || sessionId.isNullOrBlank()) {
            onDispose { }
        } else {
            val registration = FirebaseFirestore.getInstance()
                .collection("families").document(familyId)
                .collection("audioSessions").document(sessionId)
                .addSnapshotListener { snapshot, _ ->
                    val status = snapshot?.getString("status") ?: return@addSnapshotListener
                    monitorStatus = status
                    if (status == pl.familylocator.shared.AudioMonitorProtocol.STATUS_STOPPED ||
                        status == pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED ||
                        status == pl.familylocator.shared.AudioMonitorProtocol.STATUS_DECLINED
                    ) {
                        monitorSessionId = null
                    }
                }
            onDispose { registration.remove() }
        }
    }

    LaunchedEffect(state.familyId, state.selectedChildUid, tab) {
        if (state.familyId != null && state.selectedChildUid != null && tab == Tab.CURRENT) {
            // One short refresh when the parent opens the live view. Continuous
            // polling keeps the child in high-frequency mode and drains its battery.
            viewModel.requestLocationBurst()
        }
    }

    MaterialTheme {
        Scaffold(
            bottomBar = {
                if (state.familyId != null && routeDetail == null) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = tab == Tab.CURRENT,
                            onClick = { tab = Tab.CURRENT },
                            icon = { Text("●") },
                            label = { Text("Teraz") }
                        )
                        NavigationBarItem(
                            selected = monitorSessionId != null,
                            onClick = { if (monitorSessionId == null) startMonitor() else stopMonitor() },
                            icon = { Text("◉") },
                            label = { Text("Interkom") }
                        )
                        NavigationBarItem(
                            selected = tab == Tab.SETTINGS,
                            onClick = { tab = Tab.SETTINGS },
                            icon = { Text("☰") },
                            label = { Text("Menu") }
                        )
                        NavigationBarItem(
                            selected = tab == Tab.HISTORY,
                            onClick = { tab = Tab.HISTORY },
                            icon = { Text("▤") },
                            label = { Text("Historia") }
                        )
                    }
                }
            }
        ) { padding ->
            when {
                state.loading -> ParentLoadingScreen(Modifier.padding(padding))
                state.familyId == null -> SetupScreen(
                    modifier = Modifier.padding(padding),
                    error = state.error,
                    onCreate = viewModel::createFamily,
                    onSignIn = viewModel::signInParent,
                    onRegister = viewModel::registerParent
                )
                else -> if (routeDetail != null) {
                    RouteDetailScreen(
                        modifier = Modifier.padding(padding),
                        route = routeDetail.orEmpty(),
                        onBack = { routeDetail = null }
                    )
                } else when (tab) {
                    Tab.CURRENT -> CurrentScreen(
                        modifier = Modifier.padding(padding),
                        latest = state.latest,
                        history = state.history,
                        monitorStatus = monitorStatus,
                        monitorEnabled = state.selectedChildUid != null,
                        onNavigate = { point ->
                            val uri = android.net.Uri.parse("google.navigation:q=${point.latitude},${point.longitude}")
                            val navigation = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            val fallback = android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("geo:${point.latitude},${point.longitude}?q=${point.latitude},${point.longitude}")
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching {
                                if (navigation.resolveActivity(appContext.packageManager) != null) {
                                    appContext.startActivity(navigation)
                                } else {
                                    appContext.startActivity(fallback)
                                }
                            }
                        }
                    )
                    Tab.HISTORY -> HistoryScreen(
                        modifier = Modifier.padding(padding),
                        history = state.history,
                        error = state.error,
                        onBack = { tab = Tab.CURRENT },
                        onOpenRoute = { routeDetail = it }
                    )
                    Tab.PLACES -> PlacesScreen(
                        modifier = Modifier.padding(padding),
                        latest = state.latest,
                        places = state.flags,
                        onAdd = viewModel::addFlag,
                        onUpdate = viewModel::updateFlag,
                        onDelete = viewModel::deleteFlag,
                        onMove = viewModel::moveFlag
                    )
                    Tab.SETTINGS -> SettingsScreen(
                        children = state.children,
                        selectedChildUid = state.selectedChildUid,
                        safetyEvents = state.safetyEvents,
                        onSelectChild = viewModel::selectChild,
                        onCall = viewModel::requestCall,
                        onVolumeDown = { viewModel.adjustCallVolume(-1) },
                        onVolumeUp = { viewModel.adjustCallVolume(1) },
                        monitorActive = monitorSessionId != null,
                        monitorStatus = monitorStatus,
                        onStartMonitor = ::startMonitor,
                        onStopMonitor = ::stopMonitor,
                        onOpenPlaces = { tab = Tab.PLACES },
                        onCreatePairingCode = viewModel::createPairingCode,
                        pairingCode = state.pairingCode,
                        locationProfile = state.locationProfile,
                        onLocationProfileChange = viewModel::setLocationProfile
                    )
                }
            }
        }
    }
}

@Composable
private fun ParentLoadingScreen(modifier: Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .background(Color.White)
            .padding(horizontal = 16.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Bieżąca lokalizacja", style = MaterialTheme.typography.titleMedium)
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        Surface(
            Modifier
                .fillMaxWidth()
                .weight(1f),
            color = Color(0xFFF0F2F0),
            shape = RoundedCornerShape(24.dp)
        ) {
            Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("Wczytuję mapę i dane rodziny…", color = Color(0xFF68706C))
                Text("Historia i lokalizacja pojawią się automatycznie.", color = Color(0xFF8A918D))
            }
        }
        Surface(
            Modifier
                .fillMaxWidth()
                .height(62.dp),
            color = Color(0xFFF5F6F5),
            shape = RoundedCornerShape(18.dp)
        ) { }
    }
}

@Composable
private fun SetupScreen(
    modifier: Modifier,
    error: String?,
    onCreate: (String) -> Unit,
    onSignIn: (String, String) -> Unit,
    onRegister: (String, String) -> Unit
) {
    var phone by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    Column(
        modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Konfiguracja rodzica", style = MaterialTheme.typography.headlineMedium)
        Text("Zaloguj konto rodzica, aby parowanie nie znikało po restarcie aplikacji.")
        OutlinedTextField(
            email,
            { email = it },
            label = { Text("E-mail rodzica") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username }
        )
        OutlinedTextField(
            password,
            { password = it },
            label = { Text("Hasło (min. 6 znaków)") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { onSignIn(email, password) }, enabled = email.isNotBlank() && password.length >= 6, modifier = Modifier.weight(1f)) { Text("Zaloguj") }
            OutlinedButton(onClick = { onRegister(email, password) }, enabled = email.isNotBlank() && password.length >= 6, modifier = Modifier.weight(1f)) { Text("Utwórz konto") }
        }
        Text("Pierwsza konfiguracja rodziny", style = MaterialTheme.typography.titleMedium)
        Text("Podaj numer, na który telefon dziecka ma dzwonić.")
        OutlinedTextField(
            value = phone,
            onValueChange = { phone = it },
            label = { Text("Numer telefonu rodzica") },
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = { onCreate(phone) },
            enabled = phone.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Utwórz rodzinę") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun CurrentScreen(
    modifier: Modifier,
    latest: LocationPoint?,
    history: List<LocationPoint>,
    monitorStatus: String,
    monitorEnabled: Boolean,
    onNavigate: (LocationPoint) -> Unit
) {
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .zIndex(2f)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Bieżąca lokalizacja", style = MaterialTheme.typography.titleMedium)
            Text(
                when (monitorStatus) {
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_ACTIVE -> "Interkom aktywny"
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_REQUESTED,
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_ACCEPTED,
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_CONNECTING,
                    "OFFER_SENT" -> "Interkom łączenie…"
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED -> "Interkom niedostępny"
                    else -> "Interkom w dolnym menu"
                },
                color = when (monitorStatus) {
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_ACTIVE -> MaterialTheme.colorScheme.primary
                    pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED -> MaterialTheme.colorScheme.error
                    else -> Color(0xFF6B6B6B)
                },
                modifier = Modifier.padding(start = 8.dp)
            )
        }
        if (latest == null) {
            Box(
                Modifier
                    .weight(1f, fill = true)
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                MapPlaceholder(
                    if (monitorEnabled) {
                        "Telefon dziecka nie przesłał jeszcze punktu"
                    } else {
                        "Brak sparowanego urządzenia"
                    }
                )
            }
        } else {
            val target = GeoPoint(latest.latitude, latest.longitude)
            val currentRoute = LocationHistorySemantics.activeRoute(history, latest.tripId)
            LiveLocationMap(
                modifier = Modifier
                    .weight(1f, fill = true)
                    .fillMaxWidth()
                    .clipToBounds()
                    .zIndex(0f),
                center = target,
                accuracyMeters = latest.accuracyMeters,
                route = currentRoute
            )
            val timestamp = remember(latest.recordedAt) {
                SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(latest.recordedAt.toDate())
            }
            Text(
                "Ostatnia lokalizacja: $timestamp\nDokładność: ${latest.accuracyMeters.toInt()} m • bateria: ${latest.batteryPercent}%",
                Modifier.padding(12.dp)
            )
            OutlinedButton(
                onClick = { onNavigate(latest) },
                modifier = Modifier.padding(horizontal = 12.dp)
            ) { Text("Nawiguj do dziecka") }
        }
    }
}

@Composable
private fun LiveLocationMap(
    modifier: Modifier,
    center: GeoPoint,
    accuracyMeters: Double,
    route: List<LocationPoint>
) {
    val context = LocalContext.current
    val mapView = remember {
        Configuration.getInstance().load(
            context,
            context.getSharedPreferences("osmdroid", android.content.Context.MODE_PRIVATE)
        )
        Configuration.getInstance().userAgentValue = "FamilyLocator/1.1.049"
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            setBuiltInZoomControls(true)
            minZoomLevel = 3.0
            maxZoomLevel = 20.0
        }
    }
    val markerOverlay = remember { CurrentLocationOverlay(center) }
    var routeOverlay by remember { mutableStateOf<OsmPolyline?>(null) }
    var accuracyOverlay by remember { mutableStateOf<Polygon?>(null) }
    var hasCentered by remember { mutableStateOf(false) }

    AndroidView(
        modifier = modifier,
        factory = { _ ->
            val routeLine = OsmPolyline(mapView).apply {
                outlinePaint.color = AndroidColor.rgb(221, 112, 18)
                outlinePaint.strokeWidth = 8f
            }
            val accuracyCircle = Polygon(mapView).apply {
                fillColor = 0x332A7FFF
                strokeColor = AndroidColor.TRANSPARENT
                strokeWidth = 0f
            }
            routeOverlay = routeLine
            accuracyOverlay = accuracyCircle
            mapView.overlays += routeLine
            mapView.overlays += accuracyCircle
            mapView.overlays += markerOverlay
            mapView
        },
        update = { map ->
            if (!hasCentered) {
                map.controller.setZoom(16.0)
                map.controller.setCenter(center)
                hasCentered = true
            }
            markerOverlay.update(center)
            routeOverlay?.setPoints(
                route.map { GeoPoint(it.latitude, it.longitude) }
            )
            accuracyOverlay?.points = Polygon.pointsAsCircle(
                center,
                accuracyMeters.coerceIn(8.0, 120.0)
            )
            map.invalidate()
        }
    )
    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose {
            mapView.onPause()
            mapView.onDetach()
        }
    }
}

@Composable
private fun OsmMap(
    modifier: Modifier,
    center: GeoPoint?,
    zoom: Double,
    recenterKey: Any?,
    overlaysKey: Any? = recenterKey,
    onMapClick: (() -> Unit)? = null,
    overlays: (MapView) -> Unit
) {
    val context = LocalContext.current
    val mapView = remember {
        Configuration.getInstance().load(
            context,
            context.getSharedPreferences("osmdroid", android.content.Context.MODE_PRIVATE)
        )
        Configuration.getInstance().userAgentValue = "FamilyLocator/1.1.049"
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            setBuiltInZoomControls(true)
            minZoomLevel = 3.0
            maxZoomLevel = 20.0
        }
    }
    var lastCenteredKey by remember { mutableStateOf<Any?>(null) }
    var lastOverlaysKey by remember { mutableStateOf<Any?>(null) }

    AndroidView(
        modifier = modifier,
        factory = { mapView },
        update = { map ->
            map.setOnClickListener { onMapClick?.invoke() }
            if (center != null && lastCenteredKey != recenterKey) {
                map.controller.setZoom(zoom)
                map.controller.setCenter(center)
                lastCenteredKey = recenterKey
            }
            // Rebuilding overlays on every Compose update makes osmdroid
            // redraw the whole layer and can make the map jump/flicker while
            // a location snapshot arrives. Keep the camera and overlays
            // intact until the actual route/flag data changes.
            if (lastOverlaysKey != overlaysKey) {
                map.overlays.clear()
                overlays(map)
                lastOverlaysKey = overlaysKey
            }
            map.invalidate()
        }
    )
    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose {
            mapView.onPause()
            mapView.onDetach()
        }
    }
}

/**
 * A stable location marker for the live map. At the normal overview zoom it
 * is a pin; after zooming in it becomes the small Google-Maps-like dot. The
 * overlay draws from the current map projection, so zooming never reloads or
 * recenters the map.
 */
private class CurrentLocationOverlay(
    location: GeoPoint
) : org.osmdroid.views.overlay.Overlay() {
    private var location: GeoPoint = location

    fun update(next: GeoPoint) {
        location = next
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val pixel = Point()
        mapView.projection.toPixels(location, pixel)
        val density = mapView.resources.displayMetrics.density
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.rgb(36, 116, 220)
            style = Paint.Style.FILL
        }
        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        val x = pixel.x.toFloat()
        val y = pixel.y.toFloat()
        if (mapView.zoomLevelDouble >= 17.0) {
            canvas.drawCircle(x, y, 8f * density, fill)
            canvas.drawCircle(x, y, 8f * density, outline)
            return
        }

        val radius = 13f * density
        canvas.drawCircle(x, y - 5f * density, radius, fill)
        canvas.drawCircle(x, y - 5f * density, radius, outline)
        val tail = Path().apply {
            moveTo(x - 8f * density, y + 4f * density)
            lineTo(x, y + 20f * density)
            lineTo(x + 8f * density, y + 4f * density)
            close()
        }
        canvas.drawPath(tail, fill)
        canvas.drawPath(tail, outline)
        canvas.drawCircle(x, y - 5f * density, 4f * density, outline)
    }
}

@Composable
private fun SettingsScreen(
    children: List<ChildAccount>,
    selectedChildUid: String?,
    safetyEvents: List<SafetyEvent>,
    onSelectChild: (String) -> Unit,
    onCall: () -> Unit,
    onVolumeDown: () -> Unit,
    onVolumeUp: () -> Unit,
    monitorActive: Boolean,
    monitorStatus: String,
    onStartMonitor: () -> Unit,
    onStopMonitor: () -> Unit,
    onOpenPlaces: () -> Unit,
    onCreatePairingCode: () -> Unit,
    pairingCode: String?,
    locationProfile: pl.familylocator.shared.LocationProfile,
    onLocationProfileChange: (pl.familylocator.shared.LocationProfile) -> Unit
) {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("parent_settings", android.content.Context.MODE_PRIVATE) }
    var movementNotifications by remember {
        mutableStateOf(preferences.getBoolean("movement_notifications", true))
    }
    var unknownCallsProtection by remember {
        mutableStateOf(preferences.getBoolean("unknown_calls_protection", false))
    }
    var childMenuExpanded by remember { mutableStateOf(false) }
    var outputRoute by remember {
        mutableStateOf(
            preferences.getString(
                AudioMonitorService.OUTPUT_ROUTE_KEY,
                AudioMonitorService.OUTPUT_ROUTE_AUTO
            ) ?: AudioMonitorService.OUTPUT_ROUTE_AUTO
        )
    }
    var outputRouteMenuExpanded by remember { mutableStateOf(false) }
    val selectedChild = children.firstOrNull { it.uid == selectedChildUid }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFFF7F7F7))
            .verticalScroll(rememberScrollState())
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color(0xFFF7F7F7),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(width = 42.dp, height = 5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFFD5D7D8))
                    )
                }
                Spacer(Modifier.height(18.dp))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    tonalElevation = 1.dp
                ) {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconBadge("⊘", Color(0xFFE85568))
                            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                Text("Ochrona przed nieznanymi połączeniami", style = MaterialTheme.typography.titleMedium)
                                Text("Blokuj połączenia spoza listy", color = Color(0xFF747474))
                            }
                            Switch(
                                checked = unknownCallsProtection,
                                onCheckedChange = {
                                    unknownCallsProtection = it
                                    preferences.edit().putBoolean("unknown_calls_protection", it).apply()
                                }
                            )
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFFD9DDDE)))
                        SettingsRow(
                            icon = "✋",
                            iconColor = Color(0xFF4CCB63),
                            title = "Ochrona przed usunięciem aplikacji",
                            subtitle = "Wymaga potwierdzenia rodzica",
                            onClick = { }
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                SettingsRow("⌖", Color(0xFF1CA35D), "Miejsca i powiadomienia", onClick = onOpenPlaces)
                SettingsRow("☁", Color(0xFFF08A18), "Czat", subtitle = "Wkrótce", onClick = { })
                SettingsRow("♧", Color(0xFFF08A18), "Sygnał", subtitle = "Meldunki bezpieczeństwa", onClick = { })
                SettingsRow("♧", Color(0xFFB85BD4), "Kontakt w razie wypadku", subtitle = "Dodaj bliskich", onClick = { })
                SettingsRow("▥", Color(0xFF159B50), "Statystyki aplikacji", onClick = { })
                SettingsRow("☷", Color(0xFFF08A18), "Ustawienia urządzenia", subtitle = selectedChild?.name ?: "Nie wybrano urządzenia") {
                    childMenuExpanded = true
                }
                DropdownMenu(expanded = childMenuExpanded, onDismissRequest = { childMenuExpanded = false }) {
                    children.forEach { child ->
                        DropdownMenuItem(
                            text = { Text(child.name) },
                            onClick = {
                                onSelectChild(child.uid)
                                childMenuExpanded = false
                            }
                        )
                    }
                }

                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(1.dp).background(Color(0xFFD2D7D5)))
                Text(
                    "Ustawienia ogólne",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    color = Color(0xFF555555)
                )
                SettingsRow("♙", Color(0xFF96999B), "Moje konto", subtitle = "Konto rodzica", onClick = { })

                Spacer(Modifier.height(8.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    tonalElevation = 1.dp
                ) {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                        Text("Śledzenie lokalizacji", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Rzadsze sprawdzanie pozycji oszczędza baterię i transfer danych " +
                                "na telefonie dziecka. Zmiana działa od razu, bez potrzeby aktualizacji aplikacji.",
                            color = Color(0xFF6B6B6B),
                            modifier = Modifier.padding(top = 2.dp, bottom = 10.dp)
                        )
                        var sliderPosition by remember(locationProfile) {
                            mutableStateOf(locationProfile.level.toFloat())
                        }
                        Slider(
                            value = sliderPosition,
                            onValueChange = { sliderPosition = it },
                            onValueChangeFinished = {
                                onLocationProfileChange(
                                    pl.familylocator.shared.LocationProfile.fromLevel(sliderPosition.roundToInt())
                                )
                            },
                            valueRange = 0f..2f,
                            steps = 1
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Oszczędzanie baterii", style = MaterialTheme.typography.bodySmall, color = Color(0xFF747474))
                            Text("Dokładność", style = MaterialTheme.typography.bodySmall, color = Color(0xFF747474))
                        }
                        Text(
                            "Wybrano: ${pl.familylocator.shared.LocationProfile.fromLevel(sliderPosition.roundToInt()).label}",
                            modifier = Modifier.padding(top = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF444444)
                        )
                    }
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable {
                            movementNotifications = !movementNotifications
                            preferences.edit()
                                .putBoolean("movement_notifications", movementNotifications)
                                .commit()
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconBadge(">", Color(0xFF96999B))
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text("Ustawienia powiadomień", style = MaterialTheme.typography.titleMedium)
                        Text("Ruch, strefy i sygnały", color = Color(0xFF747474))
                    }
                    Switch(
                        checked = movementNotifications,
                        onCheckedChange = {
                            movementNotifications = it
                            preferences.edit().putBoolean("movement_notifications", it).commit()
                        }
                    )
                }
                SettingsRow("◷", Color(0xFF96999B), "Zarządzanie subskrypcją", subtitle = "Brak aktywnej subskrypcji", onClick = { })

                Spacer(Modifier.height(8.dp))
                Text("Urządzenie dziecka", style = MaterialTheme.typography.titleMedium)
                Text("Sterowanie pozostaje dostępne z mapy i działa tylko dla wybranego urządzenia.", color = Color(0xFF6B6B6B))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onCall, enabled = selectedChild != null, modifier = Modifier.weight(1f)) {
                        Text("Zadzwoń")
                    }
                    OutlinedButton(
                        onClick = if (monitorActive) onStopMonitor else onStartMonitor,
                        enabled = monitorActive || selectedChild != null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (monitorActive) "Stop interkomu" else "Interkom")
                    }
                }
                Text("Głośność rozmowy", modifier = Modifier.padding(top = 8.dp), color = Color(0xFF6B6B6B))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onVolumeDown, enabled = selectedChild != null, modifier = Modifier.weight(1f)) { Text("Głośność −") }
                    OutlinedButton(onClick = onVolumeUp, enabled = selectedChild != null, modifier = Modifier.weight(1f)) { Text("Głośność +") }
                }
                Text("Wyjście dźwięku interkomu", modifier = Modifier.padding(top = 8.dp), color = Color(0xFF6B6B6B))
                Box {
                    OutlinedButton(onClick = { outputRouteMenuExpanded = true }) {
                        Text(
                            when (outputRoute) {
                                AudioMonitorService.OUTPUT_ROUTE_HEADPHONES -> "Słuchawki / Bluetooth"
                                AudioMonitorService.OUTPUT_ROUTE_SPEAKER -> "Głośnik telefonu"
                                else -> "Automatycznie"
                            }
                        )
                    }
                    DropdownMenu(
                        expanded = outputRouteMenuExpanded,
                        onDismissRequest = { outputRouteMenuExpanded = false }
                    ) {
                        listOf(
                            AudioMonitorService.OUTPUT_ROUTE_AUTO to "Automatycznie",
                            AudioMonitorService.OUTPUT_ROUTE_HEADPHONES to "Słuchawki / Bluetooth",
                            AudioMonitorService.OUTPUT_ROUTE_SPEAKER to "Głośnik telefonu"
                        ).forEach { (route, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    outputRoute = route
                                    preferences.edit()
                                        .putString(AudioMonitorService.OUTPUT_ROUTE_KEY, route)
                                        .apply()
                                    outputRouteMenuExpanded = false
                                }
                            )
                        }
                    }
                }
                Text(
                    "Wybór zostanie użyty przy następnym uruchomieniu interkomu. " +
                        "Słuchawki muszą być połączone z telefonem rodzica przed kliknięciem Interkom.",
                    color = Color(0xFF6B6B6B),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Powiadomienia ruchu: ${if (movementNotifications) "włączone" else "wyłączone"}. " +
                        "Jedno na rozpoczęcie ruchu; kolejne po 10 min postoju.",
                    color = Color(0xFF6B6B6B),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp)
                )
                OutlinedButton(onClick = onCreatePairingCode, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text("Wygeneruj kod parowania")
                }
                pairingCode?.let { Text("Kod parowania: $it", modifier = Modifier.padding(top = 6.dp)) }
                safetyEvents.firstOrNull()?.let { event ->
                    Text(
                        "Ostatni meldunek: ${if (event.type == "CHECK_IN") "jestem bezpieczny" else event.type}",
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                Text(
                    when (monitorStatus) {
                        pl.familylocator.shared.AudioMonitorProtocol.STATUS_ACTIVE ->
                            "Interkom działa — mikrofon dziecka jest połączony."
                        pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED ->
                            "Nie udało się zestawić połączenia interkomu. Sprawdź połączenie internetowe i spróbuj ponownie."
                        else ->
                            "Interkom wymaga zgody udzielonej na telefonie dziecka i aktywnego połączenia internetowego."
                    },
                    color = Color(0xFF6B6B6B),
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun IconBadge(glyph: String, color: Color) {
    Box(
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(color.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center
    ) {
        Text(glyph, color = color, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun SettingsRow(
    icon: String,
    iconColor: Color,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconBadge(icon, iconColor)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            subtitle?.let { Text(it, color = Color(0xFF777777)) }
        }
        Text("›", style = MaterialTheme.typography.headlineMedium, color = Color(0xFF303030))
    }
}

@Composable
private fun HistoryScreen(
    modifier: Modifier,
    history: List<LocationPoint>,
    error: String?,
    onBack: () -> Unit,
    onOpenRoute: (List<LocationPoint>) -> Unit
) {
    val dayFormat = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }
    val groups = history
        .sortedByDescending { it.recordedAt }
        .groupBy { dayFormat.format(it.recordedAt.toDate()) }
    val availableDays = groups.keys.toList()
    var dayMenuExpanded by remember { mutableStateOf(false) }
    var selectedDay by rememberSaveable { mutableStateOf<String?>(null) }
    var expandedRouteKey by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(availableDays) {
        if (selectedDay == null || availableDays.none { it == selectedDay }) {
            selectedDay = availableDays.firstOrNull()
            expandedRouteKey = null
        }
    }

    val points = selectedDay?.let(groups::get).orEmpty().sortedBy { it.recordedAt }
    val routes = segmentRoutes(points)

    Column(modifier.fillMaxSize().background(Color.White)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color.White,
            shadowElevation = 1.dp
        ) {
            Row(
                Modifier.fillMaxWidth().height(62.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).clickable(onClick = onBack),
                    contentAlignment = Alignment.Center
                ) {
                    Text("←", style = MaterialTheme.typography.headlineSmall)
                }
                Text(
                    "Trasy",
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(Modifier.size(48.dp))
            }
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            error?.let {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFFFFF1F0),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Text("Nie udało się odświeżyć historii: $it", color = Color(0xFF9B332A), modifier = Modifier.padding(14.dp))
                }
            }

            Box(Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { dayMenuExpanded = true },
                    enabled = availableDays.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(selectedDay?.let(::formatDayHeading) ?: "Brak historii")
                }
                DropdownMenu(
                    expanded = dayMenuExpanded,
                    onDismissRequest = { dayMenuExpanded = false }
                ) {
                    availableDays.forEach { day ->
                        DropdownMenuItem(
                            text = { Text(formatDayHeading(day)) },
                            onClick = {
                                selectedDay = day
                                expandedRouteKey = null
                                dayMenuExpanded = false
                            }
                        )
                    }
                }
            }

            if (routes.isEmpty()) {
                RouteEmptyState()
            } else {
                Surface(
                    color = Color(0xFFF0F1F1),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        formatDayHeading(selectedDay.orEmpty()),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        color = Color(0xFF5F6365),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                Text("Osobne trasy dziecka", style = MaterialTheme.typography.titleMedium)
                routes.forEachIndexed { index, route ->
                    val routeKey = "${route.firstOrNull()?.id}-${route.lastOrNull()?.id}-$index"
                    RouteHistoryCard(
                        route = route,
                        routeIndex = index,
                        expanded = expandedRouteKey == routeKey,
                        onToggleExpanded = {
                            expandedRouteKey = if (expandedRouteKey == routeKey) null else routeKey
                        },
                        onOpenMap = { onOpenRoute(route) }
                    )
                }
            }
        }
    }
}

@Composable
private fun RouteDetailScreen(
    modifier: Modifier,
    route: List<LocationPoint>,
    onBack: () -> Unit
) {
    val validRoute = route.filter { point ->
        point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0 &&
            (point.latitude != 0.0 || point.longitude != 0.0)
    }
    val displayRoute = compactRoute(validRoute)
    val first = displayRoute.firstOrNull() ?: validRoute.firstOrNull()
    val last = displayRoute.lastOrNull() ?: validRoute.lastOrNull()
    val center = if (displayRoute.isNotEmpty()) {
        GeoPoint(
            displayRoute.map { it.latitude }.average(),
            displayRoute.map { it.longitude }.average()
        )
    } else null
    val span = if (displayRoute.isNotEmpty()) {
        maxOf(
            displayRoute.maxOf { it.latitude } - displayRoute.minOf { it.latitude },
            displayRoute.maxOf { it.longitude } - displayRoute.minOf { it.longitude }
        )
    } else 0.0
    val zoom = when {
        span < 0.001 -> 17.0
        span < 0.005 -> 15.0
        span < 0.02 -> 13.0
        span < 0.1 -> 11.0
        else -> 9.0
    }
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    Column(modifier.fillMaxSize().background(Color.White)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color.White,
            shadowElevation = 1.dp
        ) {
            Row(
                Modifier.fillMaxWidth().height(62.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).clickable(onClick = onBack),
                    contentAlignment = Alignment.Center
                ) { Text("←", style = MaterialTheme.typography.headlineSmall) }
                Text(
                    "Trasa",
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(Modifier.size(48.dp))
            }
        }
        if (center == null || first == null || last == null) {
            MapPlaceholder("Brak wystarczających danych trasy")
        } else {
            OsmMap(
                modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                center = center,
                zoom = zoom,
                recenterKey = "route-detail-${first.id}-${last.id}",
                overlaysKey = "route-detail-${first.id}-${last.id}-${displayRoute.size}"
            ) { map ->
                if (displayRoute.size >= 2) {
                    map.overlays += OsmPolyline(map).apply {
                        setPoints(displayRoute.map { GeoPoint(it.latitude, it.longitude) })
                        outlinePaint.color = AndroidColor.rgb(211, 105, 13)
                        outlinePaint.strokeWidth = 8f
                    }
                }
                map.overlays += OsmMarker(map).apply {
                    position = GeoPoint(first.latitude, first.longitude)
                    title = "START"
                    setAnchor(OsmMarker.ANCHOR_CENTER, OsmMarker.ANCHOR_CENTER)
                }
                map.overlays += OsmMarker(map).apply {
                    position = GeoPoint(last.latitude, last.longitude)
                    title = "FINISH"
                    setAnchor(OsmMarker.ANCHOR_CENTER, OsmMarker.ANCHOR_CENTER)
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                color = Color(0xFFFFF6EA),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        "${timeFormat.format(first.recordedAt.toDate())} → ${timeFormat.format(last.recordedAt.toDate())}",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "${String.format(Locale.getDefault(), "%.1f", routeDistanceMeters(displayRoute) / 1000.0)} km • " +
                            "${displayRoute.size} punktów po odfiltrowaniu postoju",
                        color = Color(0xFF6E7375)
                    )
                    Text("Możesz swobodnie przesuwać i powiększać mapę.", color = Color(0xFF6E7375))
                }
            }
        }
    }
}

private fun formatDayHeading(day: String): String {
    val iso = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    val yesterday = iso.format(java.util.Date(System.currentTimeMillis() - 86_400_000L))
    if (day == yesterday) return "Wczoraj"
    val date = runCatching { iso.parse(day) }.getOrNull() ?: return day
    val polish = Locale("pl", "PL")
    return SimpleDateFormat("EEEE, dd MMMM", polish).format(date).replaceFirstChar {
        if (it.isLowerCase()) it.titlecase(polish) else it.toString()
    }
}

private fun segmentRoutes(points: List<LocationPoint>): List<List<LocationPoint>> =
    LocationHistorySemantics.segmentRoutes(points)

private fun compactRoute(route: List<LocationPoint>): List<LocationPoint> =
    LocationHistorySemantics.compactRoute(route)

@Composable
private fun RouteEmptyState() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFFF7F7F7),
        shape = RoundedCornerShape(22.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("Brak tras", style = MaterialTheme.typography.titleLarge)
            Text(
                "Gdy telefon dziecka prześle punkty ruchu, pojawią się tutaj osobne odcinki podróży.",
                color = Color(0xFF6E7375),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun RouteHistoryCard(
    route: List<LocationPoint>,
    routeIndex: Int,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onOpenMap: () -> Unit
) {
    if (route.isEmpty()) return
    val context = LocalContext.current
    val start = route.first()
    val finish = route.last()
    val startFallback = coordinateLabel(start)
    val finishFallback = coordinateLabel(finish)
    var startAddress by remember(start.id) { mutableStateOf(startFallback) }
    var finishAddress by remember(finish.id) { mutableStateOf(finishFallback) }
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val distanceKm = routeDistanceMeters(route) / 1000.0
    val durationMinutes = ((finish.recordedAt.seconds - start.recordedAt.seconds) / 60L).coerceAtLeast(0L)
    val maxSpeed = route.maxOfOrNull { it.speedMetersPerSecond }?.times(3.6) ?: 0.0
    val minLat = route.minOf { it.latitude }
    val maxLat = route.maxOf { it.latitude }
    val minLon = route.minOf { it.longitude }
    val maxLon = route.maxOf { it.longitude }
    val center = GeoPoint((minLat + maxLat) / 2.0, (minLon + maxLon) / 2.0)
    val span = maxOf(maxLat - minLat, maxLon - minLon)
    val zoom = when {
        span < 0.001 -> 17.0
        span < 0.005 -> 15.0
        span < 0.02 -> 13.0
        span < 0.1 -> 11.0
        else -> 9.0
    }

    LaunchedEffect(start.id, finish.id) {
        val addresses = withContext(Dispatchers.IO) {
            runCatching {
                val geocoder = Geocoder(context, Locale.getDefault())
                val startLine = geocoder.getFromLocation(start.latitude, start.longitude, 1)
                    ?.firstOrNull()?.getAddressLine(0).orEmpty().ifBlank { startFallback }
                val finishLine = geocoder.getFromLocation(finish.latitude, finish.longitude, 1)
                    ?.firstOrNull()?.getAddressLine(0).orEmpty().ifBlank { finishFallback }
                startLine to finishLine
            }.getOrDefault(startFallback to finishFallback)
        }
        startAddress = addresses.first
        finishAddress = addresses.second
    }

    val validRoute = route.filter { point ->
        point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0 &&
            (point.latitude != 0.0 || point.longitude != 0.0)
    }
    val compactValidRoute = compactRoute(validRoute)
    val hasMapData = compactValidRoute.size >= 2
    val routeKey = "${start.id}-${finish.id}-$routeIndex"

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clickable(onClick = onToggleExpanded),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Column {
            Box(Modifier.fillMaxWidth().height(190.dp)) {
                if (hasMapData) {
                    OsmMap(
                        modifier = Modifier.fillMaxSize().clipToBounds(),
                        center = center,
                        zoom = zoom,
                        recenterKey = "route-$routeKey",
                        onMapClick = onOpenMap
                    ) { map ->
                        map.overlays += OsmPolyline(map).apply {
                            setPoints(compactValidRoute.map { GeoPoint(it.latitude, it.longitude) })
                            outlinePaint.color = AndroidColor.rgb(211, 105, 13)
                            outlinePaint.strokeWidth = 8f
                        }
                        map.overlays += OsmMarker(map).apply {
                            position = GeoPoint(start.latitude, start.longitude)
                            title = "START"
                            setAnchor(OsmMarker.ANCHOR_CENTER, OsmMarker.ANCHOR_CENTER)
                        }
                        map.overlays += OsmMarker(map).apply {
                            position = GeoPoint(finish.latitude, finish.longitude)
                            title = "FINISH"
                            setAnchor(OsmMarker.ANCHOR_CENTER, OsmMarker.ANCHOR_CENTER)
                        }
                    }
                } else {
                    MapPlaceholder("Brak wystarczających danych mapy")
                }
                Row(
                    Modifier.fillMaxWidth().padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RouteChip(
                        "odległość: ${String.format(Locale.getDefault(), "%.1f", distanceKm)} km",
                        Modifier.weight(0.9f)
                    )
                    RouteChip(
                        if (maxSpeed > 0.1) {
                            "maksymalna prędkość: ${String.format(Locale.getDefault(), "%.1f", maxSpeed)} km/h"
                        } else {
                            "maksymalna prędkość: brak danych"
                        },
                        Modifier.weight(1.35f)
                    )
                }
                Row(
                    Modifier.align(Alignment.BottomStart).padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RouteEndpointChip("START", Color(0xFF65D89B))
                    RouteEndpointChip("FINISH", Color(0xFFE9A4B1))
                }
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "${timeFormat.format(start.recordedAt.toDate())} → ${timeFormat.format(finish.recordedAt.toDate())}",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text("${durationMinutes} min", color = Color(0xFF707070))
                }
                Text(
                    "${String.format(Locale.getDefault(), "%.1f", distanceKm)} km • ${route.size} punktów",
                    color = Color(0xFF707070),
                    modifier = Modifier.padding(top = 2.dp)
                )
                RouteAddressLine("●", Color(0xFF65D89B), startAddress)
                RouteAddressLine("●", Color(0xFFE9A4B1), finishAddress)
                Text(
                    if (expanded) "Zwiń szczegóły" else "Dowiedz się więcej ›",
                    color = Color(0xFFD06D0D),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 12.dp).clickable(
                        onClick = if (expanded) onToggleExpanded else onOpenMap
                    )
                )
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    RouteDetails(
                        route = route,
                        durationMinutes = durationMinutes,
                        maxSpeed = maxSpeed,
                        timeFormat = timeFormat
                    )
                }
            }
        }
    }
}

@Composable
private fun MapPlaceholder(message: String) {
    Box(
        Modifier.fillMaxSize().background(Color(0xFFEFF1EE)),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Mapa trasy", style = MaterialTheme.typography.titleMedium, color = Color(0xFF5E6461))
            Text(message, color = Color(0xFF7A807D))
        }
    }
}

@Composable
private fun RouteEndpointChip(label: String, color: Color) {
    Surface(
        color = Color.White.copy(alpha = 0.94f),
        shape = RoundedCornerShape(10.dp),
        tonalElevation = 2.dp
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("●", color = color, modifier = Modifier.padding(end = 4.dp))
            Text(label, color = Color(0xFF454545), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun RouteDetails(
    route: List<LocationPoint>,
    durationMinutes: Long,
    maxSpeed: Double,
    timeFormat: SimpleDateFormat
) {
    val first = route.first()
    val last = route.last()
    val averageAccuracy = route.map { it.accuracyMeters }.filter { it > 0.0 }.average()
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        color = Color(0xFFFFF6EA),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Szczegóły trasy", style = MaterialTheme.typography.titleSmall)
            Text("Start: ${timeFormat.format(first.recordedAt.toDate())}")
            Text("Koniec: ${timeFormat.format(last.recordedAt.toDate())}")
            Text("Czas przejazdu: ${durationMinutes} min")
            Text("Maksymalna prędkość: ${if (maxSpeed > 0.1) String.format(Locale.getDefault(), "%.1f km/h", maxSpeed) else "brak danych"}")
            Text("Średnia dokładność: ${if (averageAccuracy > 0.0) "${averageAccuracy.toInt()} m" else "brak danych"}")
            Text("Bateria na końcu: ${last.batteryPercent}%")
        }
    }
}

@Composable
private fun RouteChip(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = Color.White.copy(alpha = 0.92f),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 2.dp
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            color = Color(0xFF454545),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun RouteAddressLine(marker: String, color: Color, address: String) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(marker, color = color, modifier = Modifier.padding(end = 8.dp))
        Text(address, color = Color(0xFF505050))
    }
}

private fun coordinateLabel(point: LocationPoint): String =
    String.format(Locale.getDefault(), "%.5f, %.5f", point.latitude, point.longitude)

private fun routeDistanceMeters(points: List<LocationPoint>): Double {
    val earthRadiusMeters = 6_371_000.0
    return points.zipWithNext().sumOf { (from, to) ->
        val lat1 = Math.toRadians(from.latitude)
        val lat2 = Math.toRadians(to.latitude)
        val dLat = Math.toRadians(to.latitude - from.latitude)
        val dLon = Math.toRadians(to.longitude - from.longitude)
        val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(lat1) * kotlin.math.cos(lat2) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
        earthRadiusMeters * 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
    }
}

@Composable
private fun PlacesScreen(
    modifier: Modifier,
    latest: LocationPoint?,
    places: List<PlaceFlag>,
    onAdd: (String, Double, Double, Double) -> Unit,
    onUpdate: (PlaceFlag, String, Double) -> Unit,
    onDelete: (PlaceFlag) -> Unit,
    onMove: (PlaceFlag, Double, Double) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var radius by remember { mutableStateOf("150") }
    Column(
        modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Miejsca", style = MaterialTheme.typography.headlineMedium)
        Text("Flaga zostanie dodana w bieżącej lokalizacji dziecka.")
        OsmMap(
            modifier = Modifier.fillMaxWidth().height(220.dp),
            center = latest?.let { GeoPoint(it.latitude, it.longitude) },
            zoom = 15.0,
            recenterKey = "places",
            overlaysKey = places.joinToString("|") { flag ->
                "${flag.id}:${flag.latitude}:${flag.longitude}:${flag.radiusMeters}:${flag.childInside}"
            }
        ) { map ->
            places.forEach { flag ->
                val flagPoint = GeoPoint(flag.latitude, flag.longitude)
                map.overlays += Polygon(map).apply {
                    points = Polygon.pointsAsCircle(flagPoint, flag.radiusMeters)
                    fillColor = 0x332A66FF
                    strokeColor = AndroidColor.rgb(42, 102, 255)
                    strokeWidth = 2f
                }
                map.overlays += OsmMarker(map).apply {
                    position = flagPoint
                    title = flag.name
                    setAnchor(OsmMarker.ANCHOR_CENTER, OsmMarker.ANCHOR_BOTTOM)
                    setDraggable(true)
                    setOnMarkerDragListener(object : OsmMarker.OnMarkerDragListener {
                        override fun onMarkerDrag(marker: OsmMarker) = Unit
                        override fun onMarkerDragStart(marker: OsmMarker) = Unit
                        override fun onMarkerDragEnd(marker: OsmMarker) {
                            onMove(flag, marker.position.latitude, marker.position.longitude)
                        }
                    })
                }
            }
        }
        OutlinedTextField(name, { name = it }, label = { Text("Nazwa, np. Dom") })
        OutlinedTextField(radius, { radius = it }, label = { Text("Promień w metrach") })
        Button(
            onClick = {
                latest?.let {
                    onAdd(name, it.latitude, it.longitude, radius.toDoubleOrNull() ?: 150.0)
                    name = ""
                }
            },
            enabled = latest != null && name.isNotBlank()
        ) { Text("Dodaj flagę") }
        places.forEach { flag ->
            var editing by remember(flag.id) { mutableStateOf(false) }
            var editedName by remember(flag.id) { mutableStateOf(flag.name) }
            var editedRadius by remember(flag.id) { mutableStateOf(flag.radiusMeters.toInt().toString()) }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${flag.name}: ${if (flag.childInside) "w środku" else "poza strefą"}")
                    if (editing) {
                        OutlinedTextField(editedName, { editedName = it }, label = { Text("Nazwa") })
                        OutlinedTextField(editedRadius, { editedRadius = it }, label = { Text("Promień w metrach") })
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onUpdate(flag, editedName, editedRadius.toDoubleOrNull() ?: flag.radiusMeters); editing = false }) { Text("Zapisz") }
                            OutlinedButton(onClick = { editing = false }) { Text("Anuluj") }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { editing = true }) { Text("Edytuj") }
                            OutlinedButton(onClick = { onDelete(flag) }) { Text("Usuń") }
                        }
                    }
                }
            }
        }
    }
}
