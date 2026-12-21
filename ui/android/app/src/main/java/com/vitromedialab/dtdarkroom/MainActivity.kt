package com.vitromedialab.dtdarkroom

import android.graphics.Color
import android.os.Bundle
import com.vitromedialab.dtdarkroom.session.EngineHolder
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.vitromedialab.dtdarkroom.ui.DarkroomViewModel
import com.vitromedialab.dtdarkroom.ui.library.AppRoot
import com.vitromedialab.dtdarkroom.ui.library.LibraryViewModel
import com.vitromedialab.dtdarkroom.ui.theme.DtTheme

class MainActivity : ComponentActivity() {
    private val vm: DarkroomViewModel by viewModels()
    private val lib: LibraryViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // a fresh launch opens the library; only a return after Android killed the app in the
        // background (it hands back saved state) goes back to the photo that was open
        if (savedInstanceState == null && !com.vitromedialab.dtdarkroom.ui.library.LibraryStore.started) EngineHolder.freshStart = true
        // edge to edge (enforced at targetSdk 35+): transparent bars, light icons on the dark UI;
        // DarkroomScreen pads every inset itself
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        com.vitromedialab.dtdarkroom.session.EngineService.clearStale(this)
        if (savedInstanceState == null) intent?.data?.let { lib.showDarkroom(); vm.openUri(it) }
        // the library is home; AppRoot shows the loupe and DarkroomScreen from it
        setContent { DtTheme { AppRoot(vm, lib) } }
    }

    /** backgrounded: save the session (the process may be killed now) and trim darktable */
    override fun onResume() {
        super.onResume()
        lib.onResume()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) { vm.onStop(); lib.onStop() }
    }
}
