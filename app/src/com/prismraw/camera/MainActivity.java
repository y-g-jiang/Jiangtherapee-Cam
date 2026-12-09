package com.prismraw.camera;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;

/** UI owns controls and presentation only. Sensor buffers never enter this class. */
public final class MainActivity extends Activity implements CameraEngine.Listener {
    private static final int BG=Ui.DARK,PANEL=Ui.SURFACE,TEXT=Ui.FOREGROUND,MUTED=Ui.DIM,ACCENT=0xffe16d63;
    private final InstantExposurePreview instantExposure=new InstantExposurePreview();
    private final InstantPreview.Stats previewLookStats=new InstantPreview.Stats();
    private android.view.OrientationEventListener deviceOrientation;private int deviceDegrees;private CameraEngine engine;private CameraEngine.Lens lens;private TextureView preview;private GridViewfinder grid;
    private FrameLayout finderStage,finder;
    private Size rawSize;
    private CameraCatalog.Output sensorOutput=CameraCatalog.Output.DEFAULT;
    private TextView status,observed,resolution,parameterTitle,parameterValue,hint;private Button shutter,isoButton,timeButton,focusButton,wbButton,evButton,autoButton;
    private LinearLayout lensRow,parameterTray,controlDrawer;private Button drawerToggle;private float touchX,touchY;private SeekBar slider;private boolean resumed,manual,manualFocus,whiteLocked,updating;private String parameter="EV";
    private Button meteringButton;
    private ExposureMetering meteringMode;
    private boolean forceBaseIso;
    private boolean singlePreviewTouch;
    private PointF previewClick;
    private int focusTapVersion;
    private int currentIso=100,requestedIso=100;private long currentTime=10000000,requestedTime=10000000;private float currentFocus;private int evIndex;
    private static final String SINGLE_DNG_LABEL="单帧 DNG";
    private static final String N7_LABEL="JSR N7";
    private static final String N7_PLATFORM_NOTICE_SHOWN="n7PlatformNoticeShown";
    private static final String SUPER_RAW_LABEL="SuperRAW";
    private static final String NIGHT_LABEL="夜景";
    private static final boolean SHOW_NIGHT_MODE=false;
    private final BroadcastReceiver hdrFinished=new BroadcastReceiver(){
        @Override public void onReceive(Context context,Intent intent){refreshThumbnail();showRenderError();}
    };
    private void showRenderError(){
        SharedPreferences prefs=getSharedPreferences("renderStatus",0);
        String error=prefs.getString("error",null);
        if(error!=null){prefs.edit().remove("error").apply();Toast.makeText(this,error,Toast.LENGTH_LONG).show();}
    }
    private Button rawKey, styleKey;
    private int singleStyle = CaptureStyles.NONE, filmStock;
    private int previewStyle = -1;
    private ImageView thumbnail;
    private CancellationSignal thumbnailRequest;
    private final java.util.concurrent.ExecutorService thumbnailWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private View gridKey;
    private static final int SINGLE_DNG=0;
    private static final int SUPER_RAW=9;
    private static final int NIGHT=7;
    private static final int N7=10;
    private static final int IMPORT_CAMERA_PROFILE=72;
    private int captureMode=SINGLE_DNG;
    private boolean superRawQa;
    private final InstantPerformance instantPerf=new InstantPerformance();private boolean instantProcessing;
    private double[] previewAudit;private int previewAuditCount;private long lastPreviewAudit;
    private boolean cameraReady,cameraStartRequested;private Size previewSize;private int selectedIndex;
    private String cameraUnavailableMessage="相机正在准备，请稍后再试";
    private Toast nightNotice;
    private enum N7State { IDLE, ARMED, CAPTURING, PROCESSING }
    private N7State n7State=N7State.IDLE;
    private int n7Captured;
    private Button n7Bar;
    private ClipDrawable n7Fill;
    private boolean n7Installed;
    private N7Htp.Fallback n7FallbackEvent, n7AcknowledgedFallback;
    private AlertDialog n7PlatformNotice;
    private AlertDialog n7FallbackDialog;
    private TextView n7FallbackDetails;
    private String n7DiagnosticReport;
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private final Handler instantMain=new Handler(Looper.getMainLooper());
    private String lastInstantResult="";
    private final Runnable instantPoll=new Runnable(){public void run(){
        if(!resumed)return;
        String result=InstantService.prefs(MainActivity.this).getString("result","");
        if(!result.isEmpty()&&!result.equals(lastInstantResult)){
            lastInstantResult=result;
            Uri image=Uri.parse(result);
            SharedPreferences instantPrefs=InstantService.prefs(MainActivity.this);
            String preset=CaptureStyles.instantPreset(activeSingleStyle());
            if(preset!=null && preset.equals(instantPrefs.getString("captureResultPreset","")))
                instantExposure.result(MainActivity.this,preview,image,instant5000KLocked());
            refreshThumbnail(image);
        }
        boolean wasInstant=instantProcessing;instantProcessing=InstantService.busy(MainActivity.this);
        if(instantProcessing||wasInstant)status.setText(InstantService.prefs(MainActivity.this).getString("message","一瞬处理中"));
        instantExposure.maybe(MainActivity.this,preview,activeSingleStyle(),cameraReady);instantMain.postDelayed(this,500);
    }};

    @Override public void onCreate(Bundle state){super.onCreate(state);
        SharedPreferences preferences = getSharedPreferences("preferences",0);
        meteringMode=ExposureMetering.read(preferences.getString(ExposureMetering.PREFERENCE,null));
        forceBaseIso=preferences.getBoolean(ExposureMetering.FORCE_BASE_ISO,false);
        int storedStyle = preferences.getInt("singleStyle", CaptureStyles.NONE);
        singleStyle = CaptureStyles.supported(storedStyle) ? storedStyle : CaptureStyles.NONE;
        filmStock = Math.max(0, Math.min(FilmStocks.NAMES.length - 1, preferences.getInt("captureStock",0)));
        superRawQa="com.jcam.camera.superrawqa".equals(getPackageName()) && VivoAihdr.available(this);
        captureMode=sessionMode(state,superRawQa,VivoNight.available(this));
        if(state==null&&getIntent().hasExtra("captureMode")){
            int requested=getIntent().getIntExtra("captureMode",SINGLE_DNG);
            captureMode=availableMode(requested,superRawQa,VivoNight.available(this))?requested:SINGLE_DNG;
        }
        n7Installed=N7Job.available(this);
        if(captureMode==N7){
            if(n7Installed)n7State=state==null||state.getBoolean("n7Armed")?N7State.ARMED:N7State.IDLE;
            else captureMode=SINGLE_DNG;
        }
        deviceOrientation=new android.view.OrientationEventListener(this){public void onOrientationChanged(int angle){if(angle<0)return;deviceDegrees=((angle+45)/90*90)%360;if(engine!=null)engine.deviceDegrees=deviceDegrees;}};getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);buildUi();}
    static int sessionMode(Bundle state,boolean superRawQa,boolean night){
        int initial=superRawQa?SUPER_RAW:N7;
        int mode=state==null?initial:state.getInt("sessionMode",initial);
        return availableMode(mode,superRawQa,night)?mode:SINGLE_DNG;
    }
    private static boolean availableMode(int mode,boolean superRawQa,boolean night) {
        return mode==SINGLE_DNG||mode==N7||(mode==SUPER_RAW&&superRawQa)||(mode==NIGHT&&SHOW_NIGHT_MODE&&night);
    }
    @Override protected void onSaveInstanceState(Bundle state){super.onSaveInstanceState(state);state.putInt("sessionMode",captureMode);state.putBoolean("n7Armed",n7State==N7State.ARMED);}
    private TextView text(String value,int size,int color){TextView v=new TextView(this);v.setText(value);v.setTextColor(color);v.setTextSize(size);v.setGravity(Gravity.CENTER_VERTICAL);v.setFontFeatureSettings("tnum");return v;}
    private GradientDrawable shape(int fill,int radius){GradientDrawable s=new GradientDrawable();s.setColor(fill);s.setCornerRadius(dp(radius));return s;}
    private Button button(String label,View.OnClickListener action){Button b=Ui.button(this,label,false,true,action);b.setTextSize(13);b.setPadding(dp(8),0,dp(8),0);return b;}
    private LinearLayout row(){LinearLayout r=new LinearLayout(this);r.setGravity(Gravity.CENTER_VERTICAL);return r;}
    private void addEqual(LinearLayout r,View v,int height){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(height),1);p.setMargins(dp(3),0,dp(3),0);r.addView(v,p);}
    private void buildUi(){
        Ui.window(this,true);LinearLayout root=Ui.column(this);root.setBackgroundColor(BG);Ui.insets(this,root,0);SupportPanel.content(this,root,true);
        LinearLayout top=row();
        top.setPadding(dp(12),0,dp(12),0);
        rawKey=button("单帧 DNG  ▾",v->showCaptureMenu());
        rawKey.setTag("raw_menu");
        rawKey.setBackground(Ui.ripple(this,PANEL,24));
        top.addView(rawKey,new LinearLayout.LayoutParams(-2,dp(48)));
        TextView title=Ui.overline(this,"JCAM",MUTED);
        title.setGravity(Gravity.CENTER);
        top.addView(title,new LinearLayout.LayoutParams(0,-1,1));
        gridKey=Ui.iconButton(this,"grid","构图线",true,v->grid.toggle());
        top.addView(gridKey,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout.LayoutParams settingsSize=new LinearLayout.LayoutParams(dp(48),dp(48));
        settingsSize.leftMargin=dp(8);
        top.addView(Ui.iconButton(this,"settings","拍摄设置",true,v->showSettings()),settingsSize);
        root.addView(top,new LinearLayout.LayoutParams(-1,dp(58)));
        finderStage=new FrameLayout(this);
        root.addView(finderStage,new LinearLayout.LayoutParams(-1,0,1));
        finder=new FrameLayout(this);
        finder.setBackground(shape(Color.BLACK,14));finder.setClipToOutline(true);
        preview=new TextureView(this);finder.addView(preview,new FrameLayout.LayoutParams(-1,-1));
        grid=new GridViewfinder(this);finder.addView(grid,new FrameLayout.LayoutParams(-1,-1));
        finderStage.addView(finder,new FrameLayout.LayoutParams(-1,-1,Gravity.TOP|Gravity.CENTER_HORIZONTAL));
        finderStage.addOnLayoutChangeListener((v,l,t,r,b,oldL,oldT,oldR,oldB)->layoutFinder());
        LinearLayout readings=row();readings.setPadding(dp(10),0,dp(10),0);
        readings.setBackground(shape(0xad171816,12));
        resolution=text("正在连接相机",11,TEXT);readings.addView(resolution);
        observed=text("",11,TEXT);observed.setPadding(dp(12),0,0,0);readings.addView(observed);
        FrameLayout.LayoutParams readingsSize=new FrameLayout.LayoutParams(-2,dp(26),Gravity.TOP|Gravity.START);
        readingsSize.setMargins(dp(12),dp(10),dp(10),0);finder.addView(readings,readingsSize);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener(){public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){startCameraIfNeeded();}public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){transformPreview();}public boolean onSurfaceTextureDestroyed(SurfaceTexture t){cameraStartRequested=false;if(engine!=null)engine.close();cameraReady=false;return true;}public void onSurfaceTextureUpdated(SurfaceTexture t){instantPerf.frame(instantProcessing);previewLookStats.frame();if(previewAudit!=null){long now=System.nanoTime();if(lastPreviewAudit!=0&&previewAuditCount<previewAudit.length)previewAudit[previewAuditCount++]=(now-lastPreviewAudit)/1e6;lastPreviewAudit=now;}}});
        preview.setOnTouchListener(this::touchPreview);
        preview.setOnClickListener(v->{
            PointF point=previewClick;
            if(point==null)focusPreview(grid.imageBounds.centerX(),grid.imageBounds.centerY());
            else focusPreview(point.x,point.y);
        });
        preview.setContentDescription("取景，轻点指定持续对焦区域。上下滑动控制栏，左右滑动切换镜头。");
        LinearLayout dock=Ui.column(this);
        finderStage.addView(dock,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        LinearLayout strip=row();strip.setGravity(Gravity.CENTER);strip.setPadding(dp(12),dp(4),dp(12),dp(4));
        HorizontalScrollView lensScroll=new HorizontalScrollView(this);
        lensScroll.setHorizontalScrollBarEnabled(false);lensRow=row();lensRow.setBackground(shape(0xb520211f,26));
        lensScroll.addView(lensRow);strip.addView(lensScroll);dock.addView(strip,new LinearLayout.LayoutParams(-1,dp(56)));
        controlDrawer=Ui.column(this);controlDrawer.setPadding(dp(8),dp(4),dp(8),dp(4));
        controlDrawer.setVisibility(View.GONE);controlDrawer.setBackground(shape(0xc01e1f1c,16));
        LinearLayout.LayoutParams drawerSize=new LinearLayout.LayoutParams(-1,-2);
        drawerSize.setMargins(dp(8),0,dp(8),dp(4));dock.addView(controlDrawer,0,drawerSize);
        LinearLayout drawerHeader=row();
        drawerHeader.addView(text("拍摄参数",15,TEXT),new LinearLayout.LayoutParams(0,-2,1));
        autoButton=button("自动",v->resetAutomatic());drawerHeader.addView(autoButton);
        drawerToggle=button("收起",v->setDrawer(false));drawerHeader.addView(drawerToggle);
        drawerHeader.setPadding(dp(12),0,0,0);controlDrawer.addView(drawerHeader);
        meteringButton=button("",v->showMeteringOptions());
        controlDrawer.addView(meteringButton,new LinearLayout.LayoutParams(-1,dp(42)));
        refreshMeteringOptions();
        parameterTray=Ui.column(this);parameterTray.setVisibility(View.GONE);parameterTray.setPadding(dp(22),dp(8),dp(22),0);LinearLayout caption=row();parameterTitle=text("曝光补偿",12,MUTED);caption.addView(parameterTitle,new LinearLayout.LayoutParams(0,dp(28),1));parameterValue=text("0.0 EV",18,ACCENT);caption.addView(parameterValue);parameterTray.addView(caption);slider=new SeekBar(this);slider.setMax(1000);slider.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));slider.setThumbTintList(android.content.res.ColorStateList.valueOf(ACCENT));parameterTray.addView(slider,new LinearLayout.LayoutParams(-1,dp(48)));controlDrawer.addView(parameterTray);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onStartTrackingTouch(SeekBar s){}public void onStopTrackingTouch(SeekBar s){}public void onProgressChanged(SeekBar s,int p,boolean user){if(user&&!updating)changeParameter(p);}});
        LinearLayout controls=row();controls.setPadding(dp(8),0,dp(8),0);
        evButton=button("EV",v->toggleParameter("EV"));isoButton=button("ISO",v->toggleParameter("ISO"));
        timeButton=button("快门",v->toggleParameter("TIME"));focusButton=button("对焦",v->toggleParameter("FOCUS"));
        wbButton=button("AWB",v->toggleWhiteBalance());
        for(Button control:new Button[]{wbButton,focusButton,timeButton,isoButton,evButton}){
            control.setBackground(Ui.ripple(this,0xbc252623,24));
            control.setSingleLine(true);control.setPadding(0,0,0,0);addEqual(controls,control,48);
        }
        dock.addView(controls,new LinearLayout.LayoutParams(-1,dp(54)));
        n7Bar=button("N7",v->toggleN7());
        n7Bar.setMaxLines(2);
        n7Bar.setVisibility(View.GONE);
        n7Fill=new ClipDrawable(shape(0xff336752,8),Gravity.START,ClipDrawable.HORIZONTAL);
        n7Bar.setBackground(new LayerDrawable(new Drawable[]{shape(0xe92a2c28,8),n7Fill}));
        LinearLayout.LayoutParams n7Size=new LinearLayout.LayoutParams(-1,dp(40));
        n7Size.setMargins(dp(14),0,dp(14),dp(4));
        dock.addView(n7Bar,n7Size);
        LinearLayout capture=row();capture.setPadding(dp(14),dp(5),dp(14),dp(3));
        capture.setBackgroundColor(0x78171816);
        LinearLayout left=row();left.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        FrameLayout gallery=(FrameLayout)Ui.iconButton(this,"library","照片",true,v->showGallery());
        thumbnail=new ImageView(this);thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbnail.setBackground(shape(Color.TRANSPARENT,12));thumbnail.setClipToOutline(true);
        thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        gallery.addView(thumbnail,new FrameLayout.LayoutParams(-1,-1));
        gallery.setTag("nav_library");left.addView(gallery,new LinearLayout.LayoutParams(dp(56),dp(56)));
        capture.addView(left,new LinearLayout.LayoutParams(0,-2,1));
        shutter=button("",this::shutterPressed);
        GradientDrawable metal=new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{0xfff3eee1,0xffbab6aa,0xffe0d9ca});
        metal.setShape(GradientDrawable.OVAL);
        android.graphics.drawable.LayerDrawable release=new android.graphics.drawable.LayerDrawable(
            new android.graphics.drawable.Drawable[]{Ui.border(this,BG,0xff86847d,100),metal});
        release.setLayerInset(1,dp(5),dp(5),dp(5),dp(5));shutter.setBackground(release);
        shutter.setContentDescription("拍摄并保存原始 DNG");shutter.setEnabled(false);
        capture.addView(shutter,new LinearLayout.LayoutParams(dp(74),dp(74)));
        LinearLayout right = row();
        right.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        styleKey = button("", v -> CaptureStyles.show(this, singleStyle, filmStock, this::chooseStyle));
        styleKey.setTag("capture_stock");
        styleKey.setGravity(Gravity.CENTER);
        styleKey.setBackground(Ui.ripple(this, 0xbc252623, 14));
        styleKey.setSingleLine(false);
        styleKey.setMaxLines(2);
        styleKey.setEllipsize(android.text.TextUtils.TruncateAt.END);
        right.addView(styleKey, new LinearLayout.LayoutParams(-2, dp(54)));
        capture.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        updateStyleKey();
        dock.addView(capture);
        status=text("等待相机权限",11,TEXT);status.setGravity(Gravity.CENTER);status.setBackgroundColor(0x78171816);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);dock.addView(status,new LinearLayout.LayoutParams(-1,dp(26)));
    }
    @Override protected void onResume(){super.onResume();if(deviceOrientation!=null&&deviceOrientation.canDetectOrientation())deviceOrientation.enable();resumed=true;showN7Fallback();lastInstantResult=InstantService.prefs(this).getString("result","");instantPerf.reset(captureMode);instantMain.post(instantPoll);HdrRenderService.listen(this,hdrFinished);showRenderError();refreshThumbnail();updateMode();grid.shown=getSharedPreferences("preferences",0).getBoolean("grid",true);grid.invalidate();gridKey.setSelected(grid.shown);gridKey.setAlpha(grid.shown?1f:.65f);if(getSharedPreferences("preferences",0).getBoolean("keepScreen",true))getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.CAMERA},41);else startCameraIfNeeded();}
    @Override protected void onPause(){instantExposure.stop();if(deviceOrientation!=null)deviceOrientation.disable();previewLookStats.stop(this);previewStyle=-1;unregisterReceiver(hdrFinished);resumed=false;cameraStartRequested=false;hideN7Fallback();clearFocusMark();instantPerf.save(getApplicationContext());instantMain.removeCallbacks(instantPoll);if(thumbnailRequest!=null)thumbnailRequest.cancel();cameraReady=false;if(n7State==N7State.ARMED)n7State=N7State.IDLE;refreshCaptureControls();if(engine!=null)engine.close();super.onPause();}
    @Override protected void onDestroy(){thumbnailWorker.shutdownNow();if(engine!=null)engine.destroy();instantExposure.close();super.onDestroy();}
    @Override public void onRequestPermissionsResult(int request,String[] names,int[] values){super.onRequestPermissionsResult(request,names,values);if(request!=41)return;if(values.length>0&&values[0]==PackageManager.PERMISSION_GRANTED)startCameraIfNeeded();else{state("需要相机权限才能取景和拍摄",false);new AlertDialog.Builder(this).setTitle("允许相机权限").setMessage("允许 JCam 使用相机取景和保存原始 DNG。你也可以在照片页导入已有 DNG。").setPositiveButton("应用设置",(d,w)->startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())))).setNegativeButton("取消",null).show();}}
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(focused)startCameraIfNeeded();
    }
    private void startCameraIfNeeded(){if(!cameraStartRequested)startCamera();}
    private void startCamera(){
        cameraStartRequested=false;
        if(!resumed||!hasWindowFocus()||preview==null||!preview.isAvailable()||checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)return;
        cameraStartRequested=true;
        clearFocusMark();
        cameraReady=false;
        cameraUnavailableMessage="正在连接相机，请稍后再试";
        refreshCaptureControls();
        try{
            if(engine==null){engine=new CameraEngine(this,this);selectedIndex=CameraCatalog.main(engine.lenses);buildLenses();}
            if(engine.lenses.isEmpty()){state("系统没有开放可用的 RAW 镜头",false);return;}
            selectedIndex=Math.min(selectedIndex,engine.lenses.size()-1);lens=engine.lenses.get(selectedIndex);
            sensorOutput=outputFor(lens,captureMode);
            engine.deviceDegrees=deviceDegrees;
            engine.setMeteringOptions(meteringMode,forceBaseIso);
            engine.open(lens,preview.getSurfaceTexture(),sensorOutput);
        }catch(Exception e){state("初始化失败："+e.getMessage(),false);}
    }
    private String preferredOutput(CameraEngine.Lens selected){
        return getSharedPreferences("preferences",0).getString("rawOutput."+selected.id,CameraCatalog.Output.DEFAULT.id);
    }
    private CameraCatalog.Output outputFor(CameraEngine.Lens selected,int mode){
        List<CameraCatalog.Output> outputs=sensorOutputs(selected);
        if(usesDefaultBurstOutput(mode))return outputs.stream().filter(o->o==CameraCatalog.Output.DEFAULT)
                .findFirst().orElse(outputs.get(0));
        String wanted=preferredOutput(selected);
        CameraCatalog.Output preferred=outputs.stream().filter(o->o.id.equals(wanted)).findFirst().orElse(outputs.get(0));
        if(mode==N7 && !CameraCatalog.supportsN7Output(selected,preferred)
                && CameraCatalog.supportsN7Output(selected,CameraCatalog.Output.DEFAULT))return CameraCatalog.Output.DEFAULT;
        return preferred;
    }
    private List<CameraCatalog.Output> sensorOutputs(CameraEngine.Lens selected) {
        List<CameraCatalog.Output> outputs=CameraCatalog.outputs(selected);
        SharedPreferences preferences=getSharedPreferences("preferences",0);
        String legacy=preferences.getString("cameraProfile."+selected.id,"");
        if(!legacy.isEmpty())addProfileOutput(outputs,selected,"profile",legacy);
        JSONArray profiles=readCameraProfiles(selected);
        for(int i=0;i<profiles.length();i++){
            String json=profiles.optString(i,"");
            if(!json.isEmpty()&&!json.equals(legacy))addProfileOutput(outputs,selected,"profile:"+i,json);
        }
        return outputs;
    }
    private JSONArray readCameraProfiles(CameraEngine.Lens selected) {
        try{return new JSONArray(getSharedPreferences("preferences",0).getString("cameraProfiles."+selected.id,"[]"));}
        catch(JSONException invalid){return new JSONArray();}
    }
    private static void addProfileOutput(List<CameraCatalog.Output> outputs,CameraEngine.Lens lens,String id,String json){
        try{
            CameraProfile profile=CameraProfile.parse(json);
            if(profileSupported(lens,profile)){
                String label="镜头配置 · "+profile.name;
                if(profile.dualGain!=null)label+=" · 双增益 RAW";
                if(profile.sessionOpMode!=0)label+=" · 会话 0x"+Integer.toHexString(profile.sessionOpMode);
                outputs.add(new CameraCatalog.Output(id,label,null,profile));
            }
        }catch(JSONException invalid){android.util.Log.w("JCam","Saved camera profile is invalid",invalid);}
    }
    private void saveCameraProfile(CameraEngine.Lens selected,String json)throws JSONException{
        SharedPreferences preferences=getSharedPreferences("preferences",0);
        JSONArray profiles=readCameraProfiles(selected);
        String legacy=preferences.getString("cameraProfile."+selected.id,"");
        String id="profile";
        if(!json.equals(legacy)){
            int index=0;
            while(index<profiles.length()&&!json.equals(profiles.optString(index)))index++;
            if(index==profiles.length())profiles.put(json);
            id="profile:"+index;
        }
        preferences.edit().putString("cameraProfiles."+selected.id,profiles.toString())
                .putString("rawOutput."+selected.id,id).apply();
    }
    private static boolean profileSupported(CameraEngine.Lens selected,CameraProfile profile){
        for(CameraEngine.Lens route=selected;route!=null;route=route.alternative)
            for(CameraCatalog.Stream stream:route.streams)if(profile.supports(route,stream))return true;
        return false;
    }
    private void buildLenses(){lensRow.removeAllViews();int index=0;for(CameraEngine.Lens l:engine.lenses){final int i=index++;Button b=button(l.label(),v->{if(!resumed)return;selectedIndex=i;startCamera();});b.setContentDescription("镜头 "+l.label()+"，相机 "+l.id);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(dp(68),dp(48));p.setMargins(0,0,dp(2),0);lensRow.addView(b,p);}}
    @Override public void state(String message,boolean ready){if(isFinishing()||isDestroyed())return;cameraReady=ready&&resumed;if(!ready)cameraUnavailableMessage=message;status.setText(message);refreshCaptureControls();refreshMeteringOptions();slider.setEnabled(parameterEnabled());boolean lensRecoverable=message.startsWith("该镜头")||message.startsWith("相机会话失败")||message.startsWith("打开失败")||message.startsWith("预览启动失败")||message.startsWith("相机暂不可用");
        for(int i=0;i<lensRow.getChildCount();i++)lensRow.getChildAt(i).setEnabled(cameraReady||lensRecoverable);}
    @Override public void opened(CameraEngine.Lens opened,Size size,Size rawSize){if(!resumed)return;lens=opened;
        if(captureMode==NIGHT&&!engine.nightAvailable){
            chooseMode(SINGLE_DNG);
            showNightNotice("此镜头的 RAW 会话不支持夜景");
        }else if(captureMode==N7&&!engine.n7Available){
            chooseMode(SINGLE_DNG);
            Toast.makeText(this,"当前 RAW 会话不支持 JSR N7",Toast.LENGTH_SHORT).show();
        }else if(captureMode==SUPER_RAW&&!engine.vivoHdrAvailable){
            chooseMode(SINGLE_DNG);
        }
        previewSize=size;this.rawSize=rawSize;android.util.Log.i("JCamPreview","CAMERA_STREAM "+size);manual=false;manualFocus=false;whiteLocked=false;evIndex=0;autoButton.setText("自动");wbButton.setText("AWB");focusButton.setText("对焦");resolution.setText(String.format(Locale.US,"%s  ·  %.1f MP",sensorOutput.dcg==null?(sensorOutput.profile==null?"系统取景":"镜头配置"):(sensorOutput.dcg.lofic?"LOFIC 请求":"DCG 请求"),rawSize.getWidth()*rawSize.getHeight()/1e6));
        isoButton.setEnabled(lens.manual());timeButton.setEnabled(lens.manual());focusButton.setEnabled(lens.maxDiopters()>0);wbButton.setEnabled(Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)));
        for(int i=0;i<lensRow.getChildCount();i++){Button b=(Button)lensRow.getChildAt(i);boolean chosen=engine.lenses.get(i).id.equals(lens.id);b.setTextColor(chosen?0xffedc7a0:TEXT);b.setSelected(chosen);b.setBackground(shape(chosen?0xff393832:0x00000000,24));}
        refreshInstantWhiteBalance();selectParameter("EV");parameterTray.setVisibility(View.GONE);layoutFinder();transformPreview();
        if(n7State==N7State.ARMED)prewarmN7();
        refreshCaptureControls();
    }
    private boolean sensorRotated(){
        Integer orientation=lens==null?null:lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        return orientation==null || orientation%180!=0;
    }
    private void layoutFinder(){
        int availableWidth=finderStage.getWidth(),availableHeight=finderStage.getHeight();
        if(availableWidth<=0||availableHeight<=0)return;
        float rawWidth=rawSize==null?4:rawSize.getWidth(),rawHeight=rawSize==null?3:rawSize.getHeight();
        float imageWidth=sensorRotated()?rawHeight:rawWidth, imageHeight=sensorRotated()?rawWidth:rawHeight;
        float scale=Math.min(availableWidth/imageWidth,availableHeight/imageHeight);
        FrameLayout.LayoutParams size=(FrameLayout.LayoutParams)finder.getLayoutParams();
        int width=Math.round(imageWidth*scale), height=Math.round(imageHeight*scale);
        if(size.width!=width||size.height!=height){size.width=width;size.height=height;finder.setLayoutParams(size);}
    }
    private void transformPreview(){
        float w=preview.getWidth(),h=preview.getHeight();
        if(previewSize==null||w<=0||h<=0)return;
        boolean swapped=sensorRotated();
        float bw=swapped?previewSize.getHeight():previewSize.getWidth(),bh=swapped?previewSize.getWidth():previewSize.getHeight();
        float scale=Math.max(w/bw,h/bh);
        Matrix matrix=new Matrix();matrix.setScale(bw*scale/w,bh*scale/h,w/2,h/2);preview.setTransform(matrix);
        grid.imageBounds.set(0,0,w,h);grid.invalidate();
    }
    private boolean touchPreview(View view,MotionEvent event) {
        switch(event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchX=event.getX();
                touchY=event.getY();
                singlePreviewTouch=true;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                singlePreviewTouch=false;
                break;
            case MotionEvent.ACTION_UP:
                if(!singlePreviewTouch)break;
                float dx=event.getX()-touchX,dy=event.getY()-touchY;
                if(Math.abs(dy)>dp(48)&&Math.abs(dy)>Math.abs(dx))setDrawer(dy<0);
                else if(Math.abs(dx)>dp(64)&&Math.abs(dx)>Math.abs(dy))cycleLens(dx<0?1:-1);
                else if(Math.hypot(dx,dy)<dp(12)){
                    previewClick=new PointF(event.getX(),event.getY());
                    view.performClick();
                    previewClick=null;
                }
                break;
        }
        return true;
    }

    private void focusPreview(float viewX,float viewY) {
        RectF bounds=grid.imageBounds;
        if(!cameraReady||lens==null||rawSize==null||!bounds.contains(viewX,viewY))return;
        float x=(viewX-bounds.left)/bounds.width(),y=(viewY-bounds.top)/bounds.height();
        Integer sensor=lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        // Camera2 preview mirrors front-facing cameras after sensor orientation.
        if(lens.frontFacing)x=1-x;
        // Invert the preview rotation for Camera2's sensor coordinates.
        float sensorX=x,sensorY=y;
        switch(sensor==null?0:sensor) {
            case 90: sensorX=y; sensorY=1-x; break;
            case 180: sensorX=1-x; sensorY=1-y; break;
            case 270: sensorX=1-y; sensorY=x; break;
        }
        final int version=++focusTapVersion;
        grid.showFocus(viewX,viewY,0xffedc7a0,0);
        int mode=lens.pointFocusMode();
        boolean continuous=mode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                || mode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
        engine.focusAt(lens,sensorX,sensorY,rawSize.getWidth()/(float)rawSize.getHeight(),state->{
            if(version!=focusTapVersion||!resumed)return;
            if(manualFocus&&state!=CameraEngine.PointFocusState.UNAVAILABLE){
                manualFocus=false;
                focusButton.setText("对焦");
                if(parameter.equals("FOCUS"))selectParameter("FOCUS");
            }
            int color=state==CameraEngine.PointFocusState.FOCUSED?0xff89d0a1:
                    state==CameraEngine.PointFocusState.SEARCHING?0xffedc7a0:ACCENT;
            boolean keep=state==CameraEngine.PointFocusState.SEARCHING
                    || (continuous&&state!=CameraEngine.PointFocusState.UNAVAILABLE);
            grid.showFocus(viewX,viewY,color,keep?0:850);
        });
    }

    private void clearFocusMark() {
        focusTapVersion++;
        grid.clearFocusMark();
    }
    @Override public void observed(int iso,long ns,float diopters){
        currentIso=iso;currentTime=ns;currentFocus=diopters;
        boolean searching=!manual&&meteringMode!=ExposureMetering.STANDARD;
        observed.setText("ISO "+iso+"    "+timeLabel(ns)+(manual?"    M":searching?"    测光起点":"    A"));
    }

    private void refreshMeteringOptions(){
        meteringButton.setText("测光："+meteringMode.label+(forceBaseIso?" · 原生 ISO":""));
        meteringButton.setEnabled(cameraReady);
        if(lens!=null)isoButton.setEnabled(lens.manual());
    }

    private boolean parameterEnabled(){
        if(!cameraReady||lens==null)return false;
        if(parameter.equals("ISO"))return !forceBaseIso&&lens.manual();
        if(parameter.equals("TIME"))return lens.manual();
        if(parameter.equals("FOCUS"))return lens.maxDiopters()>0;
        Range<Integer> range=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        return !manual&&range!=null&&range.getUpper()>range.getLower();
    }

    private void showMeteringOptions(){
        if(!cameraReady)return;
        LinearLayout content=Ui.column(this);
        content.setPadding(dp(20),dp(4),dp(20),dp(8));
        RadioGroup choices=new RadioGroup(this);
        choices.setOrientation(RadioGroup.VERTICAL);
        ExposureMetering[] modes=ExposureMetering.values();
        for(ExposureMetering mode:modes){
            RadioButton option=new RadioButton(this);
            option.setId(View.generateViewId());
            option.setText(mode.label+"\n"+mode.description);
            option.setMinHeight(dp(54));
            choices.addView(option);
            if(mode==meteringMode)choices.check(option.getId());
        }
        content.addView(choices);
        CheckBox fixedIso=new CheckBox(this);
        fixedIso.setText("强制使用原生 ISO");
        fixedIso.setChecked(forceBaseIso);
        content.addView(fixedIso);
        int base=lens==null?0:lens.baseIso();
        TextView detail=new TextView(this);
        detail.setText((base>0?"当前镜头：最低模拟 ISO "+base:"当前镜头未提供可用的最低模拟 ISO")
                +"。锁定后只用快门调节曝光。高光测光支持自动曝光的普通单帧 RAW 和 JSR N7；N7 先测光，再以同一组快门和 ISO 连拍。");
        content.addView(detail);
        new AlertDialog.Builder(this).setTitle("测光方式").setView(content)
                .setNegativeButton("取消",null).setPositiveButton("应用",(d,w)->{
                    if(!cameraReady)return;
                    for(int i=0;i<choices.getChildCount();i++)if(choices.getChildAt(i).getId()==choices.getCheckedRadioButtonId())meteringMode=modes[i];
                    forceBaseIso=fixedIso.isChecked();
                    getSharedPreferences("preferences",0).edit().putString(ExposureMetering.PREFERENCE,meteringMode.name())
                            .putBoolean(ExposureMetering.FORCE_BASE_ISO,forceBaseIso).apply();
                    engine.setMeteringOptions(meteringMode,forceBaseIso);
                    if(manual&&meteringMode!=ExposureMetering.STANDARD)resetAutomatic();
                    refreshMeteringOptions();
                    selectParameter(parameter);
                }).show();
    }
    private String timeLabel(long ns){double s=ns/1e9;return s>=1?String.format(Locale.US,"%.1f s",s):"1/"+Math.max(1,Math.round(1/s))+" s";}
    private void resetAutomatic(){if(engine==null||lens==null||!cameraReady)return;clearFocusMark();manual=false;manualFocus=false;whiteLocked=false;evIndex=0;engine.manualExposure(false,currentIso,currentTime);engine.setFocus(false,0);engine.lockAwb(false);engine.setEv(0);autoButton.setText("自动");focusButton.setText("对焦");refreshInstantWhiteBalance();selectParameter("EV");}
    private boolean instant5000KLocked(){
        return getSharedPreferences("processing",0).getBoolean("instant5000K",true);
    }
    void refreshInstantWhiteBalance(){
        String preset=CaptureStyles.instantPreset(activeSingleStyle());
        boolean instant=preset!=null, locked=instant&&instant5000KLocked();
        instantExposure.stop();
        if(engine!=null)engine.setInstantWhiteBalance(instant,locked);
        previewLookStats.start(this,preset,InstantPreview.apply(preview,preset,instant&&!locked));
        wbButton.setText(locked?"5000K":instant?"AWB":whiteLocked?"WB 锁定":"AWB");
        wbButton.setContentDescription(instant?"一瞬5000K锁定，"+(locked?"已开启":"已关闭"):"白平衡");
    }
    private void toggleWhiteBalance(){if(engine==null||!cameraReady)return;if(CaptureStyles.instantPreset(activeSingleStyle())!=null){boolean on=getSharedPreferences("processing",0).getBoolean("instant5000K",true);getSharedPreferences("processing",0).edit().putBoolean("instant5000K",!on).apply();refreshInstantWhiteBalance();return;}whiteLocked=!whiteLocked;engine.lockAwb(whiteLocked);wbButton.setText(whiteLocked?"WB 锁定":"AWB");}
    private void toggleParameter(String name){if(!cameraReady||lens==null)return;setDrawer(true);boolean hide=parameterTray.getVisibility()==View.VISIBLE&&parameter.equals(name);selectParameter(name);parameterTray.setVisibility(hide?View.GONE:View.VISIBLE);if(hide)setDrawer(false);}
    private void selectParameter(String name){if(lens==null)return;parameter=name;updating=true;slider.setMax(1000);slider.setEnabled(cameraReady);for(Button b:new Button[]{evButton,isoButton,timeButton,focusButton})b.setTextColor(TEXT);
        if(name.equals("EV")){evButton.setTextColor(ACCENT);parameterTitle.setText(manual?"手动曝光 · 点击自动恢复 EV":meteringMode==ExposureMetering.STANDARD?"曝光补偿":"曝光补偿 · 仅影响测光起点");Range<Integer> range=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);int low=range==null?0:range.getLower(),high=range==null?0:range.getUpper();slider.setMax(Math.max(1,high-low));slider.setProgress(evIndex-low);parameterValue.setText(evLabel(evIndex));}
        else if(name.equals("ISO")){isoButton.setTextColor(ACCENT);parameterTitle.setText(forceBaseIso?"已锁定最低模拟 ISO":"感光度 · 调节后切换手动曝光");Range<Integer> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);if(r!=null){int v=forceBaseIso?lens.baseIso():manual?requestedIso:currentIso;slider.setProgress(logPosition(v,r.getLower(),r.getUpper()));parameterValue.setText(v>0?"ISO "+v:"不可用");}}
        else if(name.equals("TIME")){timeButton.setTextColor(ACCENT);parameterTitle.setText("手动快门 · 最慢 " + timeLabel(lens.maxShutter()));Range<Long> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);if(r!=null){long max=lens.maxShutter();long v=Math.min(max,manual?requestedTime:currentTime);slider.setProgress(logPosition(v,r.getLower(),max));parameterValue.setText(timeLabel(v));}}
        else{focusButton.setTextColor(ACCENT);parameterTitle.setText("手动对焦 · 自动键恢复 AF");slider.setProgress((int)(currentFocus/Math.max(.001f,lens.maxDiopters())*1000));parameterValue.setText(manualFocus?String.format(Locale.US,"%.2f D",currentFocus):"自动 AF");}
        slider.setEnabled(parameterEnabled());slider.setContentDescription(parameterTitle.getText());updating=false;
    }
    private int logPosition(double v,double low,double high){return high<=low?0:(int)Math.max(0,Math.min(1000,Math.log(Math.max(low,v)/low)/Math.log(high/low)*1000));}
    private double fromLog(int p,double low,double high){return low*Math.pow(high/low,p/1000.0);}
    private String evLabel(int index){Rational step=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);return String.format(Locale.US,"%+.1f EV",index*(step==null?0:step.doubleValue()));}
    private void changeParameter(int p){if(engine==null||!parameterEnabled())return;
        if(parameter.equals("EV")){Range<Integer> r=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);evIndex=p+(r==null?0:r.getLower());engine.setEv(evIndex);parameterValue.setText(evLabel(evIndex));}
        else if(parameter.equals("FOCUS")){clearFocusMark();manualFocus=true;float diopters=lens.maxDiopters()*p/1000f;engine.setFocus(true,diopters);focusButton.setText("MF");parameterValue.setText(diopters<.01?"∞":String.format(Locale.US,"%.2f D",diopters));}
        else{if(!manual){requestedIso=currentIso;requestedTime=Math.min(currentTime,lens.maxShutter());}manual=true;autoButton.setText("恢复自动");
            if(parameter.equals("ISO")){Range<Integer> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);requestedIso=(int)Math.round(fromLog(p,r.getLower(),r.getUpper()));parameterValue.setText("ISO "+requestedIso);}
            else{Range<Long> r=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);requestedTime=Math.round(fromLog(p,r.getLower(),lens.maxShutter()));parameterValue.setText(timeLabel(requestedTime));}
            engine.manualExposure(true,requestedIso,requestedTime);
        }
    }
    @Override public void burstSaved(Uri lastFrame) {
        if (resumed) refreshThumbnail(lastFrame);
    }

    private void toggleN7() {
        if (!n7Bar.isEnabled()) return;
        if (n7State == N7State.ARMED) {
            n7State = N7State.IDLE;
        } else {
            n7State = N7State.ARMED;
            prewarmN7();
        }
        refreshCaptureControls();
    }

    private void prewarmN7() {
        N7Htp.prewarm(this, fallback -> runOnUiThread(() -> n7Fallback(fallback)));
        JtlWorker.prepare(this);
    }

    @Override public void n7Fallback(N7Htp.Fallback fallback) {
        if (isFinishing() || isDestroyed() || fallback == n7AcknowledgedFallback) return;
        if (fallback != n7FallbackEvent) {
            n7FallbackEvent = fallback;
            n7DiagnosticReport = "正在检测此设备可用的加速接口…";
            Context app = getApplicationContext();
            new Thread(() -> N7Diagnostics.collect(app, report -> runOnUiThread(() -> {
                if (n7FallbackEvent != fallback || isDestroyed()) return;
                n7DiagnosticReport = report;
                if (n7FallbackDetails != null) n7FallbackDetails.setText(n7FallbackMessage());
            })), "n7-device-diagnostics").start();
        }
        showN7Fallback();
    }

    private String n7FallbackMessage() {
        return "JSR N7 的部分或全部网络已改用 CPU 推理，合成可能需要数分钟。\n\n"
                + n7FallbackEvent.reason + "\n\n" + n7DiagnosticReport;
    }

    private void showN7Fallback() {
        if (!resumed || isFinishing() || isDestroyed() || n7FallbackEvent == null
                || n7FallbackDialog != null || n7PlatformNotice != null) return;
        ScrollView scroll = new ScrollView(this);
        n7FallbackDetails = new TextView(this);
        n7FallbackDetails.setTextSize(14);
        n7FallbackDetails.setPadding(dp(24), dp(10), dp(24), dp(12));
        n7FallbackDetails.setText(n7FallbackMessage());
        scroll.addView(n7FallbackDetails);
        n7FallbackDialog = new AlertDialog.Builder(this)
                .setTitle("JSR N7 已切换到 CPU")
                .setView(scroll)
                .setPositiveButton("知道了", (dialog, which) -> acknowledgeN7Fallback())
                .setNeutralButton("复制诊断", null)
                .setOnCancelListener(dialog -> acknowledgeN7Fallback())
                .create();
        n7FallbackDialog.setOnDismissListener(dialog -> {
            if (n7FallbackDialog != dialog) return;
            n7FallbackDialog = null;
            n7FallbackDetails = null;
            showN7Fallback();
        });
        n7FallbackDialog.show();
        n7FallbackDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard != null && n7FallbackEvent != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("JSR N7 加速诊断", n7FallbackMessage()));
                Toast.makeText(this, "已复制诊断", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void acknowledgeN7Fallback() {
        n7AcknowledgedFallback = n7FallbackEvent;
        n7FallbackEvent = null;
    }

    private void hideN7Fallback() {
        AlertDialog dialog = n7FallbackDialog;
        n7FallbackDialog = null;
        n7FallbackDetails = null;
        if (dialog != null) dialog.dismiss();
    }

    private void refreshCaptureControls() {
        boolean capturing = n7State == N7State.CAPTURING;
        boolean processing = n7State == N7State.PROCESSING;
        boolean armed = n7State == N7State.ARMED;
        syncStylePreview();
        boolean canArm = captureMode == N7 && engine != null && engine.n7Available;
        shutter.setEnabled(captureMode==NIGHT || (cameraReady && !capturing));
        shutter.setAlpha(shutter.isEnabled() ? 1f : .4f);
        shutter.setContentDescription(captureMode==NIGHT?"拍摄夜景":captureMode==SUPER_RAW?"拍摄 SuperRAW":
                armed?"JSR N7 连拍并合成":"拍摄并保存原始 DNG");
        n7Bar.setVisibility(captureMode == N7 ? View.VISIBLE : View.GONE);
        n7Bar.setEnabled(cameraReady && canArm && !capturing && !processing);
        n7Bar.setAlpha(canArm || capturing || processing ? 1f : .5f);
        if (!processing) {
            n7Fill.setLevel(capturing ? n7Captured * 10000 / JsrSfBurst.N7_FRAME_COUNT : armed ? 10000 : 0);
            String hold = "请稳住手机 · " + n7Captured + "/" + JsrSfBurst.N7_FRAME_COUNT;
            n7Bar.setText(capturing ? hold : armed ? "N7 · 下一张" : "启用下一张 N7");
            n7Bar.setContentDescription(capturing ? hold
                    : armed ? "已启用下一张 N7，轻触取消" : "启用下一张 N7");
        }
    }

    @Override public void n7CaptureProgress(int captured) {
        if (isFinishing() || isDestroyed() || n7State != N7State.CAPTURING) return;
        n7Captured = captured;
        refreshCaptureControls();
    }

    @Override public void n7Progress(int done, int total) {
        if (isFinishing() || isDestroyed()) return;
        int percent = total == 0 ? 0 : done * 100 / total;
        String phase = total == 0 ? "N7 · 筛选与配准" : done >= total ? "N7 · 正在保存合成图" : "N7 · "+percent+"%";
        showN7Processing(phase, done, total);
    }

    private void showN7Processing(String phase, int done, int total) {
        n7State = N7State.PROCESSING;
        n7Fill.setLevel(total == 0 ? 0 : done * 10000 / total);
        String label = phase + "（计算中可拍摄单帧普通DNG）";
        n7Bar.setText(label);
        n7Bar.setContentDescription(label);
        refreshCaptureControls();
    }

    @Override public void n7Finished(String message, Uri result) {
        if (isFinishing() || isDestroyed()) return;
        n7State = N7State.IDLE;
        refreshCaptureControls();
        if (!resumed) return;
        if (result != null) refreshThumbnail();
        if (message != null) Toast.makeText(this,message,Toast.LENGTH_LONG).show();
    }

    @Override public void singleJpegFinished(String error) {
        if (isFinishing() || isDestroyed() || !resumed) return;
        if (error == null) refreshThumbnail();
        else Toast.makeText(this,"DNG 已保存，JPEG "+error,Toast.LENGTH_LONG).show();
    }
    @Override public void saved(RawStore.Saved file) {
        if (isDestroyed()) return;
        if (resumed) refreshThumbnail(file.uri);
        Toast.makeText(this, "已保存 " + file.name, Toast.LENGTH_SHORT).show();
    }
    private void shutterPressed(View view) {
        if (captureMode == NIGHT) {
            if (!nightCameraReady()) return;
            shutterFeedback(view);
            engine.captureNight(this::showNightNotice);
            return;
        }
        if (engine == null || !cameraReady || n7State == N7State.CAPTURING) return;
        if (captureMode == N7 && n7State == N7State.ARMED) {
            n7State = N7State.CAPTURING;
            n7Captured = 0;
            refreshCaptureControls();
            engine.captureN7(SystemClock.elapsedRealtimeNanos());
            shutterFeedback(view);
            return;
        }
        shutterFeedback(view);
        if(captureMode==SUPER_RAW)engine.captureVivoHdr(true);
        else {
            int style = activeSingleStyle();
            if (CaptureStyles.instantPreset(style) != null) {
                if (InstantService.busy(this)) {
                    Toast.makeText(this, "一瞬正在处理", Toast.LENGTH_SHORT).show();
                    return;
                }
                instantExposure.capture(preview);
            }
            engine.capture(new CaptureStyles.Shot(style, filmStock, CaptureStyles.jtlProfile(this)));
        }
    }

    private int activeSingleStyle() {
        if (captureMode == SUPER_RAW || captureMode == NIGHT || n7State == N7State.ARMED || n7State == N7State.CAPTURING) {
            return CaptureStyles.NONE;
        }
        return singleStyle;
    }

    private void chooseStyle(int style, int stock) {
        singleStyle = style;
        filmStock = stock;
        getSharedPreferences("preferences",0).edit().putInt("singleStyle",style).putInt("captureStock",stock).apply();
        updateStyleKey();
        syncStylePreview();
    }

    private void updateStyleKey() {
        String label;
        switch (singleStyle) {
            case CaptureStyles.FILM: label = FilmStocks.NAMES[filmStock]; break;
            case CaptureStyles.GREEN_MONO: label = "绿色黑白"; break;
            case CaptureStyles.DAYLIGHT: label = "一瞬 · 日光"; break;
            case CaptureStyles.LOW_LIGHT: label = "一瞬 · 低光"; break;
            case CaptureStyles.JTL: label = "JTL · " + ("classic".equals(CaptureStyles.jtlProfile(this)) ? "经典" : "生动"); break;
            default: label = "无滤镜";
        }
        styleKey.setText("滤镜库  ▴\n" + label);
        styleKey.setContentDescription("滤镜库，当前" + label);
    }

    private void syncStylePreview() {
        int style = activeSingleStyle();
        if (!resumed || style == previewStyle) return;
        previewStyle = style;
        String preset = CaptureStyles.instantPreset(style);
        refreshInstantWhiteBalance();
        if (preset != null) InstantNpuRuntime.warm(this, preset);
    }

    private void shutterFeedback(View view) {
        if (getSharedPreferences("preferences",0).getBoolean("haptic",true)) {
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        }
    }

    private void showCaptureMenu(){
        LinearLayout items=Ui.column(this);items.setPadding(dp(8),dp(8),dp(8),dp(8));
        PopupWindow popup=new PopupWindow(items,dp(208),-2,true);
        popup.setBackgroundDrawable(shape(0xff272825,18));popup.setElevation(dp(8));popup.setOutsideTouchable(true);
        CameraEngine.Lens selected=engine!=null&&!engine.lenses.isEmpty()?engine.lenses.get(selectedIndex):null;
        CameraCatalog.Output n7Output=n7Installed&&selected!=null?outputFor(selected,N7):null;
        boolean n7Supported=n7Output!=null && (n7Output.id.equals(sensorOutput.id) && cameraReady
                ? engine.n7Available : CameraCatalog.supportsN7Output(selected,n7Output));
        boolean superRawSupported=superRawQa && selected!=null && (engine.vivoHdrAvailable
                || (sensorOutput!=CameraCatalog.Output.DEFAULT && CameraCatalog.supportsDefaultVivoBurst(selected)));
        boolean nightInstalled=SHOW_NIGHT_MODE&&VivoNight.available(this);
        int nightLens=nightInstalled?nightLensIndex():-1;
        int[] modes={SINGLE_DNG,N7,SUPER_RAW,NIGHT};
        for(int mode:modes){
            if(!availableMode(mode,superRawQa,true))continue;
            boolean active=captureMode==mode;
            String label=captureModeLabel(mode);
            if(mode==NIGHT && nightLens>=0 && nightLens!=selectedIndex)
                label+=" · "+engine.lenses.get(nightLens).label();
            Button key=button(label+(active?"   ✓":""),v->{
                popup.dismiss();
                chooseMode(mode);
            });
            key.setTag("pipeline_"+mode);key.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            key.setSelected(active);key.setPadding(dp(12),0,dp(12),0);
            key.setEnabled(mode==SINGLE_DNG || mode==NIGHT || active || (mode==N7?n7Supported:superRawSupported));
            key.setBackground(Ui.ripple(this,active?0xff44453f:0xff272825,10));
            items.addView(key,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(engine!=null&&!engine.lenses.isEmpty()) {
            items.addView(button("传感器输出",v->{popup.dismiss();showSensorOutputs();}),new LinearLayout.LayoutParams(-1,dp(48)));
        }
        popup.showAsDropDown(rawKey,0,dp(4));
    }
    private void showSensorOutputs(){
        CameraEngine.Lens selected=engine.lenses.get(selectedIndex);
        List<CameraCatalog.Output> outputs=sensorOutputs(selected);
        String[] labels=outputs.stream().map(o->o.label).toArray(String[]::new);
        int active=0;
        for(int i=0;i<outputs.size();i++)if(outputs.get(i).id.equals(sensorOutput.id))active=i;
        new AlertDialog.Builder(this).setTitle("传感器输出")
                .setSingleChoiceItems(labels,active,(dialog,index)->{
                    if(n7State==N7State.CAPTURING){dialog.dismiss();return;}
                    CameraCatalog.Output requested=outputs.get(index);
                    getSharedPreferences("preferences",0).edit().putString("rawOutput."+selected.id,requested.id).apply();
                    dialog.dismiss();
                    if(usesDefaultBurstOutput(captureMode))chooseMode(SINGLE_DNG);
                    else startCamera();
                    if(captureMode==N7 && !requested.id.equals(outputFor(selected,N7).id))
                        Toast.makeText(this,"所选输出不支持 JSR N7，当前使用默认 RAW",Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("导入镜头配置",(dialog,which)->importCameraProfile())
                .setPositiveButton("厂商接口",(dialog,which)->showVendorKeys(selected))
                .setNegativeButton("关闭",null).show();
    }
    private void importCameraProfile(){
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*");
        startActivityForResult(intent,IMPORT_CAMERA_PROFILE);
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=IMPORT_CAMERA_PROFILE||result!=RESULT_OK||data==null||data.getData()==null)return;
        if(engine==null||engine.lenses.isEmpty())return;
        CameraEngine.Lens selected=engine.lenses.get(selectedIndex);
        try(java.io.InputStream input=getContentResolver().openInputStream(data.getData())){
            if(input==null)throw new java.io.IOException("无法读取镜头配置");
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            byte[] buffer=new byte[8192];int n;
            while((n=input.read(buffer))!=-1){
                if(bytes.size()+n>1024*1024)throw new java.io.IOException("镜头配置文件过大");
                bytes.write(buffer,0,n);
            }
            String json=bytes.toString("UTF-8");
            CameraProfile profile=CameraProfile.parse(json);
            if(!profileSupported(selected,profile))throw new IllegalArgumentException("此镜头没有公布配置所需的流或厂商键");
            saveCameraProfile(selected,json);
            if(captureMode==N7||usesDefaultBurstOutput(captureMode))chooseMode(SINGLE_DNG);else startCamera();
        }catch(Exception error){new AlertDialog.Builder(this).setTitle("无法导入镜头配置")
                .setMessage(error.getMessage()).setPositiveButton("关闭",null).show();}
    }
    private void showVendorKeys(CameraEngine.Lens selected){
        TreeSet<String> keys=new TreeSet<>(),sessions=new TreeSet<>();
        for(CameraEngine.Lens route=selected;route!=null;route=route.alternative){
            keys.addAll(route.vendorRequestKeys);sessions.addAll(route.vendorSessionKeys);
        }
        StringBuilder message=new StringBuilder();
        for(String key:keys)message.append(sessions.contains(key)?"[会话] ":"[请求] ").append(key).append('\n');
        if(keys.isEmpty())message.append("系统未公开厂商请求键");
        TextView view=text(message.toString(),12,TEXT);view.setTextIsSelectable(true);view.setPadding(dp(16),dp(12),dp(16),dp(12));
        ScrollView scroll=new ScrollView(this);scroll.addView(view);
        new AlertDialog.Builder(this).setTitle("厂商接口").setView(scroll).setPositiveButton("关闭",null).show();
    }
    private static boolean usesDefaultBurstOutput(int mode) {
        return mode==SUPER_RAW||mode==NIGHT;
    }
    private void showNightNotice(String message){
        if(!resumed || isFinishing() || isDestroyed())return;
        if(nightNotice!=null)nightNotice.cancel();
        nightNotice=Toast.makeText(this,message,Toast.LENGTH_SHORT);
        nightNotice.show();
    }
    private boolean nightCameraReady(){
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            showNightNotice("夜景需要相机权限");
            return false;
        }
        if(engine==null || !cameraReady){
            showNightNotice(cameraUnavailableMessage);
            return false;
        }
        return true;
    }
    private int nightLensIndex(){
        if(engine==null || engine.lenses.isEmpty())return -1;
        if(cameraReady && engine.nightAvailable)return selectedIndex;
        if((!cameraReady || sensorOutput!=CameraCatalog.Output.DEFAULT)
                && CameraCatalog.supportsDefaultNight(engine.lenses.get(selectedIndex)))return selectedIndex;
        int main=CameraCatalog.main(engine.lenses);
        if(main!=selectedIndex && CameraCatalog.supportsDefaultNight(engine.lenses.get(main)))return main;
        for(int i=0;i<engine.lenses.size();i++){
            if(i!=selectedIndex && CameraCatalog.supportsDefaultNight(engine.lenses.get(i)))return i;
        }
        return -1;
    }
    private void chooseMode(int mode){
        if(n7State==N7State.CAPTURING){
            if(mode==NIGHT)showNightNotice("JSR N7 正在连拍，结束后可切换夜景");
            return;
        }
        if(!availableMode(mode,superRawQa,true))return;
        int targetLens=selectedIndex;
        if(mode==NIGHT){
            if(!VivoNight.available(this)){
                showNightNotice("此安装包缺少夜景组件");
                return;
            }
            if(!nightCameraReady())return;
            targetLens=nightLensIndex();
            if(targetLens<0){
                showNightNotice("此设备当前没有可用于夜景的后置 RAW 镜头");
                return;
            }
        }
        boolean enteringN7 = captureMode != N7 && mode == N7;
        if(n7State!=N7State.PROCESSING){
            n7State=mode==N7?N7State.ARMED:N7State.IDLE;
            if(mode==N7)prewarmN7();
        }
        CameraCatalog.Output nextOutput=engine!=null&&!engine.lenses.isEmpty()
                ?outputFor(engine.lenses.get(targetLens),mode):null;
        boolean reopenCamera=targetLens!=selectedIndex || (nextOutput!=null&&!sensorOutput.id.equals(nextOutput.id));
        selectedIndex=targetLens;
        if(reopenCamera){
            cameraReady=false;
            cameraUnavailableMessage="正在切换相机，请稍后再试";
        }
        instantPerf.reset(mode);
        captureMode=mode;
        updateMode();
        if(reopenCamera&&resumed&&engine!=null)startCamera();
        if (enteringN7) showN7PlatformNotice();
        if(enteringN7&&nextOutput==CameraCatalog.Output.DEFAULT&&reopenCamera)
            Toast.makeText(this,"所选输出不支持 JSR N7，当前使用默认 RAW",Toast.LENGTH_SHORT).show();
    }
    private void showN7PlatformNotice() {
        SharedPreferences preferences = getSharedPreferences("preferences", MODE_PRIVATE);
        if (preferences.getBoolean(N7_PLATFORM_NOTICE_SHOWN, false)) return;
        n7PlatformNotice = new AlertDialog.Builder(this)
                .setTitle(N7_LABEL)
                .setMessage("如果超过15s合成说明尚不支持你的手机平台算子，请联系姜尧耕 18526239392")
                .setPositiveButton("知道了", null)
                .create();
        n7PlatformNotice.setOnDismissListener(dialog -> {
            n7PlatformNotice = null;
            showN7Fallback();
        });
        n7PlatformNotice.show();
        preferences.edit().putBoolean(N7_PLATFORM_NOTICE_SHOWN, true).apply();
    }
    private static String captureModeLabel(int mode){
        if(mode==N7)return N7_LABEL;
        if(mode==NIGHT)return NIGHT_LABEL;
        return mode==SUPER_RAW?SUPER_RAW_LABEL:SINGLE_DNG_LABEL;
    }
    private void updateMode(){
        String label=captureModeLabel(captureMode);
        rawKey.setText(label+"  ▾");
        rawKey.setContentDescription("采集模式，当前"+label);
        refreshCaptureControls();
    }
    private void setDrawer(boolean open){
        controlDrawer.setVisibility(open?View.VISIBLE:View.GONE);
        if(!open)parameterTray.setVisibility(View.GONE);
    }
    private void cycleLens(int direction){if(engine==null||!cameraReady||engine.lenses.size()<2)return;selectedIndex=(selectedIndex+direction+engine.lenses.size())%engine.lenses.size();startCamera();}
    @Override public boolean onKeyDown(int key,android.view.KeyEvent event){if(key==android.view.KeyEvent.KEYCODE_CAMERA&&event.getRepeatCount()==0){if(shutter.isEnabled())shutter.performClick();return true;}return super.onKeyDown(key,event);}
    private void showSettings(){Ui.navigate(this,"settings");}
    private void refreshThumbnail(){refreshThumbnail(null);}
    private void refreshThumbnail(Uri captured){
        if(thumbnailRequest!=null)thumbnailRequest.cancel();
        CancellationSignal request=new CancellationSignal();thumbnailRequest=request;
        int edge=dp(72);
        thumbnailWorker.execute(()->{
            try{
                Uri uri=captured;boolean raw=true,color=false;
                if(uri==null){
                    java.util.List<PhotoLibrary.Photo> photos=PhotoLibrary.load(this);
                    if(photos.isEmpty())return;
                    PhotoLibrary.Photo latest=photos.get(0);uri=latest.uri;raw=latest.raw;color=latest.color;
                }
                final Uri rendered=uri;
                Bitmap result=GalleryThumbnails.decode(this,uri,raw,color,edge,request);
                runOnUiThread(()->{
                    if(request.isCanceled()||isDestroyed()){if(result!=null)result.recycle();return;}
                    if(result!=null){thumbnail.setImageBitmap(result);thumbnail.setTag(rendered.toString());}
                });
            }catch(android.os.OperationCanceledException ignored){}catch(Exception | LinkageError e){
                android.util.Log.w("JCamGallery","Capture thumbnail unavailable",e);
            }
        });
    }
    Bitmap filterPreviewFrame(){if(preview==null||!preview.isAvailable())return null;return preview.getBitmap(720,Math.max(1,Math.round(720f*preview.getHeight()/Math.max(1,preview.getWidth()))));}
    private void showGallery(){Ui.navigate(this,"library");}
    private final class GridViewfinder extends View {
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);final RectF imageBounds=new RectF();boolean shown=true;
        private final Paint focusPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private float focusX,focusY;
        private int focusColor;
        private final Runnable hideFocus=this::clearFocusMark;
        GridViewfinder(Context c){super(c);setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);}
        void toggle(){shown=!shown;gridKey.setSelected(shown);gridKey.setAlpha(shown?1f:.65f);getSharedPreferences("preferences",0).edit().putBoolean("grid",shown).apply();invalidate();}
        void showFocus(float x,float y,int color,long hideAfterMs){
            removeCallbacks(hideFocus);
            focusX=x;focusY=y;focusColor=color;
            invalidate();
            if(hideAfterMs>0)postDelayed(hideFocus,hideAfterMs);
        }
        void clearFocusMark(){
            removeCallbacks(hideFocus);
            focusColor=0;
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas){
            if(imageBounds.isEmpty())return;
            if(shown){
                paint.setColor(0x55ffffff);paint.setStrokeWidth(dp(.5f));
                float x=imageBounds.left,y=imageBounds.top,w=imageBounds.width(),h=imageBounds.height();
                for(int i=1;i<=2;i++){canvas.drawLine(x+w*i/3,y,x+w*i/3,y+h,paint);canvas.drawLine(x,y+h*i/3,x+w,y+h*i/3,paint);}
            }
            if(focusColor!=0){
                float r=dp(19),stroke=dp(2),margin=r+stroke;
                float x=Math.max(Math.max(0,imageBounds.left)+margin,Math.min(Math.min(getWidth(),imageBounds.right)-margin,focusX));
                float y=Math.max(Math.max(0,imageBounds.top)+margin,Math.min(Math.min(getHeight(),imageBounds.bottom)-margin,focusY));
                focusPaint.setStyle(Paint.Style.STROKE);
                focusPaint.setStrokeWidth(stroke);
                focusPaint.setColor(focusColor);
                focusPaint.setShadowLayer(dp(2),0,dp(1),0xa0000000);
                canvas.drawRoundRect(x-r,y-r,x+r,y+r,dp(4),dp(4),focusPaint);
            }
        }
    }
}
