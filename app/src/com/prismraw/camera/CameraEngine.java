package com.prismraw.camera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.InputConfiguration;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.util.*;
import android.view.PixelCopy;
import android.view.Surface;
import org.json.*;
import java.io.File;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class CameraEngine {
    private static final long MAX_MANUAL_SHUTTER_NS = 62_500_000L;
    private static final long OPEN_TIMEOUT_MS = 4000;
    private static final long OPEN_RETRY_DELAY_MS = 500;
    private static final long AVAILABILITY_TIMEOUT_MS = 10000;
    private static final int MAX_OPEN_RETRIES = 3;

    interface Listener {
        void state(String text,boolean ready);
        void opened(Lens lens,Size previewSize,Size rawSize);
        void observed(int iso,long exposureNs,float diopters);
        void saved(RawStore.Saved file);
        void singleJpegFinished(String error);
        void burstSaved(android.net.Uri lastFrame);
        void n7CaptureProgress(int captured);
        void n7Progress(int done, int total);
        void n7Fallback(N7Htp.Fallback fallback);
        void n7Finished(String message, android.net.Uri result);
    }
    enum PointFocusState { SEARCHING, FOCUSED, UNFOCUSED, UNAVAILABLE }

    private static final class TapFocus {
        final MeteringRectangle[] region;
        final Consumer<PointFocusState> result;
        final int mode;
        long firstFrame = Long.MAX_VALUE;
        boolean waiting = true;
        PointFocusState state;

        TapFocus(MeteringRectangle region, int mode, Consumer<PointFocusState> result) {
            this.region = new MeteringRectangle[]{region};
            this.mode = mode;
            this.result = result;
        }

        boolean continuous() { return mode != CaptureRequest.CONTROL_AF_MODE_AUTO; }
    }
    private static final class FocusHold {
        final float distance;
        Float lastDistance;
        int stableFrames;
        boolean submitted, settled;

        FocusHold(float distance) { this.distance = distance; }
    }
    static final class Lens {
        final String id,openId; final float equivalent; final CameraCharacteristics characteristics; final List<CameraCatalog.Stream> streams; final float focal; Lens alternative;
        final Set<CaptureRequest.Key<?>> requestKeys;
        final List<VendorDcg> dcgModes;
        final Set<String> physicalRequestKeys;
        final Set<String> vendorRequestKeys, vendorSessionKeys;
        final boolean disableLoficForDcg;
        final boolean frontFacing, listedOwner;
        Lens(String id,String openId,CameraCharacteristics c,CameraCharacteristics owner,List<CameraCatalog.Stream> streams,float focal,int facing,boolean listedOwner){this.id=id;this.openId=openId;this.equivalent=CameraCatalog.equivalent(c,focal);characteristics=c;this.streams=streams;this.focal=focal;
            this.listedOwner=listedOwner;
            frontFacing=facing==CameraCharacteristics.LENS_FACING_FRONT;
            requestKeys=new HashSet<>(owner.getAvailableCaptureRequestKeys());
            vendorRequestKeys=new HashSet<>(CameraProfile.vendorNames(owner,false));
            vendorSessionKeys=new HashSet<>(CameraProfile.vendorNames(owner,true));
            dcgModes=VendorDcg.discover(c,owner);
            physicalRequestKeys=id.equals(openId)?Collections.emptySet():
                    VendorDcg.names(owner.getAvailablePhysicalCameraRequestKeys());
            disableLoficForDcg=!dcgModes.isEmpty()&&VendorDcg.canDisableLofic(owner);
        }
        String label(){if(frontFacing)return "前置 "+id;return equivalent>0?String.format(Locale.US,"%.0f mm",equivalent):String.format(Locale.US,"相机 %s",id);}
        boolean manual(){return requestKeys.contains(CaptureRequest.SENSOR_EXPOSURE_TIME)&&requestKeys.contains(CaptureRequest.SENSOR_SENSITIVITY)
                &&requestKeys.contains(CaptureRequest.CONTROL_AE_MODE)&&characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!=null&&characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!=null&&has(characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);}
        int baseIso() {
            Range<Integer> range=characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            return !manual()?0:AutoExposure.baseIso(range.getLower(),
                    characteristics.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY));
        }
        long maxShutter(){
            Range<Long> r=characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            return r==null?MAX_MANUAL_SHUTTER_NS:r.clamp(MAX_MANUAL_SHUTTER_NS);
        }
        long autoShutterLimitNs(){
            return AutoExposure.handheldLimitNs(equivalent);
        }
        Range<Integer> limitedAeFps(){
            Range<Integer>[] ranges=characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            Range<Integer> best=null;
            int target=(int)Math.ceil(AutoExposure.equivalentOrDefault(equivalent));
            // Prefer the lowest available FPS that meets the cap, or the fastest floor available.
            if(ranges!=null)for(Range<Integer> fps:ranges){
                int lower=fps.getLower();
                if(best==null){best=fps;continue;}
                int current=best.getLower();
                if((current<target && lower>current) ||
                    (lower>=target && lower<current) ||
                    (lower==current && Math.abs(fps.getUpper()-30)<Math.abs(best.getUpper()-30)))best=fps;
            }
            return best;
        }
        float maxDiopters(){if(!requestKeys.contains(CaptureRequest.LENS_FOCUS_DISTANCE))return 0;Float v=characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);return v==null?0:v;}
        int pointFocusMode(){
            Integer regions=characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            if(regions==null || regions<=0 || !requestKeys.contains(CaptureRequest.CONTROL_AF_MODE)
                    || !requestKeys.contains(CaptureRequest.CONTROL_AF_REGIONS))
                return CaptureRequest.CONTROL_AF_MODE_OFF;
            int[] modes=characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if(has(modes,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))return CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
            if(has(modes,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))return CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
            if(has(modes,CaptureRequest.CONTROL_AF_MODE_AUTO) && requestKeys.contains(CaptureRequest.CONTROL_AF_TRIGGER))
                return CaptureRequest.CONTROL_AF_MODE_AUTO;
            return CaptureRequest.CONTROL_AF_MODE_OFF;
        }
    }
    final ArrayList<Lens> lenses=new ArrayList<>();
    private final Context context;private final Listener listener;private final CameraManager manager;
    private final HandlerThread thread=new HandlerThread("Prism-Camera");private final Handler worker;private final Handler main=new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService burstWriter=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService previewMeter=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final AtomicBoolean previewReadback=new AtomicBoolean();
    private CameraDevice device;private CameraCaptureSession session;private ImageReader reader,lowGainReader;private Surface previewSurface;
    private ImageWriter remosaicWriter;
    private SurfaceTexture activeTexture;
    private Runnable openTimeout, openRetry;
    private CameraManager.AvailabilityCallback retryAvailability;
    private int openRetries;
    private CaptureRequest.Builder repeating;private Lens lens;private int generation;private long captureSequence;private boolean ready,busy;
    private CameraCatalog.Output output=CameraCatalog.Output.DEFAULT;
    private CameraCatalog.Stream activeStream;
    volatile boolean jpegMode,instant5000K;volatile int deviceDegrees;private InstantWhiteBalance fixedWhite;
    private boolean instantStyle, repeatingUsedInstant5000K;
    volatile boolean n7Available, vivoHdrAvailable, nightAvailable;
    private boolean jsrSfAvailable;
    private volatile boolean burstWriting;
    private Image pendingImage,pendingLowGain;private CaptureResult pendingResult;
    private TotalCaptureResult remosaicInputResult;
    private Long remosaicTimestamp;
    private boolean remosaicSubmitted;
    private int iso=100,ev=0;private long exposure=10000000L;private boolean manual,awbLock;
    private boolean metered;private int observedIso=100;private long observedExposure=10000000;private float observedFocus;private long lastUi,lastExposureAudit;
    private ExposureMetering meteringMode=ExposureMetering.STANDARD;
    private boolean forceBaseIso;
    private HighlightCapture highlightCapture;
    private int observedFlickerHz;
    private Rect focusCrop;
    private TapFocus tapFocus;
    private FocusHold focusHold;
    private Runnable shotAfterFocus;
    private final Runnable focusTimeout = this::pointFocusTimedOut;
    private final Runnable focusSettleTimeout = this::focusDidNotSettle;
    private final Runnable captureTimeout=()->failCapture("拍摄超时，请重试");
    private long pendingJsrSfShutterAt, minBurstFrameDuration;
    private boolean pendingJsrSfTca, pendingJsrSfArtifact, pendingN7, n7CapturePending;
    private Runnable n7MeterTimeout;
    private final Runnable jsrSfMeteringTimeout=()->{
        pendingJsrSfShutterAt=0;
        String message = (pendingN7 ? "N7" : "JSR-SF") + " 自动测光超时，请重试";
        failN7Capture(message);
        status(message,ready);
    };
    CameraEngine(Context context,Listener listener)throws Exception{
        this.context=context.getApplicationContext();this.listener=listener;manager=(CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        discover();thread.start();worker=new Handler(thread.getLooper());
    }
    private static boolean has(int[] values,int wanted){if(values!=null)for(int v:values)if(v==wanted)return true;return false;}
    private void discover()throws Exception{
        JSONObject audit=new JSONObject();audit.put("model",Build.MODEL);audit.put("manufacturer",Build.MANUFACTURER);audit.put("sdk",Build.VERSION.SDK_INT);
        JSONArray cameras=new JSONArray();
        String[] listed=manager.getCameraIdList();
        lenses.addAll(CameraCatalog.discover(manager,listed,cameras));
        audit.put("listedCameraIds",new JSONArray(Arrays.asList(listed)));
        audit.put("cameras",cameras);RawStore.audit(context,"capabilities.json",audit);
        android.util.Log.i("JCamCapabilities","listedCameraIds="+audit.getJSONArray("listedCameraIds"));
        for(int i=0;i<cameras.length();i++){
            JSONObject camera=cameras.getJSONObject(i);
            JSONObject entry=new JSONObject();
            for(String key:new String[]{"id","openId","route","listedOwner","rawStreams","hardwareRemosaic","dcgWords","reportedDcgWords","loficSessionRequest","physicalCameraIds","cfa"})
                if(camera.has(key))entry.put(key,camera.get(key));
            android.util.Log.i("JCamCapabilities",entry.toString());
        }
    }
    private void status(String s,boolean r){main.post(()->listener.state(s,r));}
    void open(Lens selected, SurfaceTexture texture, CameraCatalog.Output selectedOutput) {
        worker.post(()->{
            output=selectedOutput;
            openRetries=0;
            openWorker(selected,texture);
        });
    }
    @SuppressLint("MissingPermission") private void openWorker(Lens selected,SurfaceTexture texture){
        closeWorker();activeTexture=texture;metered=false;lens=selected;fixedWhite=null;manual=false;awbLock=false;ev=0;final int token=++generation;
        if (lens.streams.stream().noneMatch(stream -> CameraCatalog.supports(lens, stream, output))) {
            routeFailed(texture,"该镜头没有公开所选 RAW 输出");
            return;
        }
        status("正在连接相机",false);
        Log.i("JCamCamera", "Opening camera " + selected.openId + " for lens " + selected.id);
        try{
            manager.openCamera(lens.openId,new CameraDevice.StateCallback(){
                public void onOpened(CameraDevice d){
                    if(token!=generation){d.close();return;}
                    cancelOpenWait();
                    device=d;
                    configure(token,texture,0);
                }
                public void onDisconnected(CameraDevice d){
                    d.close();
                    if(token==generation) retryOpen(texture,"打开失败：相机已断开",true);
                }
                public void onError(CameraDevice d,int error){
                    d.close();if(token!=generation)return;
                    Log.w("JCamCamera", "Camera " + selected.openId + " callback error " + error);
                    String message="相机暂不可用（"+error+"）";
                    switch(error){
                        case ERROR_CAMERA_IN_USE:
                        case ERROR_MAX_CAMERAS_IN_USE:
                            retryOpen(texture,"打开失败：相机正被占用",true);
                            break;
                        case ERROR_CAMERA_DEVICE:
                            recoverOpenRoute(texture,message);
                            break;
                        case ERROR_CAMERA_SERVICE:
                            retryOpen(texture,message,false);
                            break;
                        case ERROR_CAMERA_DISABLED:
                            stopOpening("打开失败：系统已禁止相机访问");
                            break;
                        default:
                            stopOpening(message);
                    }
                }
            },worker);
            openTimeout=()->{
                if(token==generation) recoverOpenRoute(texture,"打开失败：连接相机超时");
            };
            worker.postDelayed(openTimeout,OPEN_TIMEOUT_MS);
        }catch(IllegalArgumentException e){routeFailed(texture,"打开失败："+e.getMessage());}
        catch(CameraAccessException e){
            Log.w("JCamCamera", "Cannot open camera " + selected.openId + " (" + e.getReason() + ")", e);
            switch(e.getReason()){
                case CameraAccessException.CAMERA_IN_USE:
                case CameraAccessException.MAX_CAMERAS_IN_USE:
                    retryOpen(texture,"打开失败：相机正被占用",true);
                    break;
                case CameraAccessException.CAMERA_DISCONNECTED:
                    if(lens.alternative!=null)routeFailed(texture,"打开失败：相机已断开");
                    else retryOpen(texture,"打开失败：相机已断开",true);
                    break;
                case CameraAccessException.CAMERA_ERROR:
                    recoverOpenRoute(texture,"打开失败：相机设备异常");
                    break;
                case CameraAccessException.CAMERA_DISABLED:
                    String detail=String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
                    if(detail.contains("from background"))
                        retryOpen(texture,"打开失败：系统尚未允许前台相机访问",false);
                    else if(detail.contains("sensor privacy"))
                        stopOpening("打开失败：请开启系统相机访问");
                    else
                        stopOpening("打开失败：系统已禁止相机访问");
                    break;
                default:
                    stopOpening("打开失败："+e.getMessage());
            }
        }catch(SecurityException e){
            Log.w("JCamCamera", "Permission denied for camera " + selected.openId, e);
            stopOpening("打开失败：请允许 JCam 使用相机");
        }catch(RuntimeException e){closeWorker();status("打开失败："+e.getMessage(),false);}

    }
    private void recoverOpenRoute(SurfaceTexture texture,String message){
        if(lens.alternative!=null) routeFailed(texture,message);
        else retryOpen(texture,message,false);
    }
    private void stopOpening(String message){
        closeWorker();
        status(message,false);
    }
    private void retryOpen(SurfaceTexture texture,String failure,boolean waitForAvailability){
        if(openRetries>=MAX_OPEN_RETRIES){stopOpening(failure);return;}
        Lens selected=lens;
        closeWorker();
        int token=generation;
        int attempt=++openRetries;
        Log.i("JCamCamera", "Waiting to reopen camera " + selected.openId + " (" + attempt + "/" + MAX_OPEN_RETRIES + "): " + failure);
        status("等待相机恢复（"+attempt+"/"+MAX_OPEN_RETRIES+"）",false);
        Runnable reopen=()->{
            if(token==generation)openWorker(selected,texture);
        };
        // An unlisted owner may never receive an availability callback.
        if(!waitForAvailability||!selected.listedOwner){
            openRetry=reopen;
            worker.postDelayed(openRetry,OPEN_RETRY_DELAY_MS);
            return;
        }
        retryAvailability=new CameraManager.AvailabilityCallback(){
            @Override public void onCameraAvailable(String id){
                if(token==generation&&this==retryAvailability&&selected.openId.equals(id))reopen.run();
            }
        };
        openRetry=()->{
            if(token==generation)stopOpening(failure);
        };
        worker.postDelayed(openRetry,AVAILABILITY_TIMEOUT_MS);
        try{
            manager.registerAvailabilityCallback(retryAvailability,worker);
        }catch(RuntimeException e){
            retryAvailability=null;
            Log.w("JCamCamera", "Cannot observe availability for camera " + selected.openId, e);
            stopOpening(failure);
        }
    }
    private void cancelOpenWait(){
        if(openTimeout!=null){worker.removeCallbacks(openTimeout);openTimeout=null;}
        if(openRetry!=null){worker.removeCallbacks(openRetry);openRetry=null;}
        if(retryAvailability!=null){
            manager.unregisterAvailabilityCallback(retryAvailability);
            retryAvailability=null;
        }
    }
    private void routeFailed(SurfaceTexture texture,String message){
        Lens next=lens.alternative;
        if(next!=null){openWorker(next,texture);return;}
        stopOpening(message);
    }
    private void configure(int token,SurfaceTexture texture,int index){
        if(token!=generation)return;
        releaseStreams();
        while (index < lens.streams.size()
                && !CameraCatalog.supports(lens, lens.streams.get(index), output)) index++;
        if(index>=lens.streams.size()){
            if(output.profile!=null&&output.profile.sessionOpMode!=0){
                routeFailed(texture,"系统未确认支持所选厂商专用会话和 RAW 流");return;
            }
            routeFailed(texture,"该镜头的 RAW 和预览组合不可用，请切换传感器输出或镜头");return;
        }
        CameraCatalog.Stream stream=lens.streams.get(index);
        int nextIndex=index+1;
        Runnable retry=()->worker.post(()->configure(token,texture,nextIndex));
        try{
            DualGainProfile dual=output.profile==null?null:output.profile.dualGain;
            if((dual!=null||stream.remosaic)&&jpegMode)throw new IllegalStateException("该配置仅支持 RAW");
            texture.setDefaultBufferSize(stream.preview.getWidth(),stream.preview.getHeight());
            previewSurface=new Surface(texture);
            Size captureSize=stream.raw;
            if(jpegMode){Size[] choices=lens.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.JPEG);Size best=null;double score=Double.MAX_VALUE;for(Size s:choices){long pixels=(long)s.getWidth()*s.getHeight();if(pixels>16000000L)continue;double rank=Math.abs(Math.log((double)s.getWidth()/s.getHeight()/(4.0/3)))*10+Math.abs(Math.log(pixels/12582912.0));if(rank<score){score=rank;best=s;}}if(best==null)throw new IllegalStateException("镜头未开放 JPEG");captureSize=best;}
            final Size actualSize=captureSize;
            reader=ImageReader.newInstance(captureSize.getWidth(),captureSize.getHeight(),jpegMode?ImageFormat.JPEG:stream.format,
                    stream.highResolution()&&!stream.remosaic?1:2);
            final ImageReader attempt=reader;
            reader.setOnImageAvailableListener(r->{
                if(token!=generation||r!=reader)return;
                Image image=null;try{image=r.acquireNextImage();if(image==null)return;
                    if(!busy){image.close();return;}
                    if (vivoHdrMetering != null) {
                        Image probe = image;
                        image = null;
                        vivoHdrMetering.accept(probe);
                        finishVivoHdrMetering();
                        return;
                    }
                    if (sfBurst!=null) {
                        int before = sfBurst.received;
                        try (Image raw=image) { sfBurst.image(raw); }
                        finally { image=null; }
                        reportN7CaptureProgress(sfBurst, before);
                        finishJsrSfIfReady();
                        return;
                    }
                    if (vivoHdrBurst != null) {
                        try (Image raw = image) { vivoHdrBurst.image(raw); }
                        finally { image = null; }
                        finishVivoHdrIfReady();
                        return;
                    }
                    if (publishingBurst) { image.close(); return; }
                    if(pendingImage!=null)pendingImage.close();pendingImage=image;tryWrite();
                }catch(Exception e){if(image!=null&&image!=pendingImage)image.close();failCapture("RAW 接收失败："+e.getMessage());}
            },worker);
            if(dual!=null){
                lowGainReader=ImageReader.newInstance(captureSize.getWidth(),captureSize.getHeight(),dual.secondFormat,2);
                lowGainReader.setOnImageAvailableListener(r->{
                    if(token!=generation||r!=lowGainReader)return;
                    Image image=null;
                    try{
                        image=r.acquireNextImage();
                        if(image==null)return;
                        if(!busy){image.close();return;}
                        if(pendingLowGain!=null)pendingLowGain.close();
                        pendingLowGain=image;
                        tryWrite();
                    }catch(Exception e){
                        if(image!=null&&image!=pendingLowGain)image.close();
                        failCapture("低增益 RAW 接收失败："+e.getMessage());
                    }
                },worker);
            }
            CameraCaptureSession.StateCallback callback=new CameraCaptureSession.StateCallback(){
                public void onConfigured(CameraCaptureSession s){
                    if(token!=generation||reader!=attempt){s.close();return;}
                    session=s;
                    try{
                        activeStream=stream;
                        if(stream.remosaic){
                            if(!s.isReprocessable())throw new IllegalStateException("硬件重排会话不可用");
                            remosaicWriter=ImageWriter.newInstance(s.getInputSurface(),1);
                        }
                        repeating=createRequest(CameraDevice.TEMPLATE_PREVIEW);repeating.addTarget(previewSurface);
                        apply(repeating);session.setRepeatingRequest(repeating.build(),previewCallback,worker);ready=true;
                        jsrSfAvailable = lens.manual() && !jpegMode && !stream.highResolution() && output.dcg==null && output.profile==null &&
                            JsrSfBurst.supports(stream.format, actualSize.getWidth(), actualSize.getHeight());
                        n7Available = !jpegMode && CameraCatalog.supportsN7(lens, stream, output);
                        boolean plainRaw = !jpegMode && output.dcg == null && output.profile == null;
                        vivoHdrAvailable = plainRaw && CameraCatalog.supportsVivoBurst(lens, stream)
                                && VivoAihdr.available(context);
                        nightAvailable = plainRaw && CameraCatalog.supportsNight(lens, stream)
                                && VivoNight.available(context);
                        if (n7Available || jsrSfAvailable || vivoHdrAvailable || nightAvailable) {
                            android.hardware.camera2.params.StreamConfigurationMap map =
                                lens.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                            try {
                                minBurstFrameDuration = Math.max(map.getOutputMinFrameDuration(stream.format, stream.raw),
                                    map.getOutputMinFrameDuration(SurfaceTexture.class, stream.preview));
                            } catch (IllegalArgumentException unavailable) {
                                minBurstFrameDuration = 0;
                            }
                        }
                        Lens current=lens;main.post(()->listener.opened(current,stream.preview,actualSize));status("准备就绪",true);
                    }catch(CameraAccessException|RuntimeException e){session=null;s.close();retry.run();}
                }
                public void onConfigureFailed(CameraCaptureSession s){
                    s.close();if(token==generation&&reader==attempt)retry.run();
                }
            };
            if(lens.id.equals(lens.openId) && !stream.maximumResolution && output.dcg==null && output.profile==null){
                device.createCaptureSession(Arrays.asList(previewSurface,reader.getSurface()),callback,worker);
            }else{
                OutputConfiguration display=new OutputConfiguration(previewSurface);
                OutputConfiguration raw=new OutputConfiguration(reader.getSurface());
                if (!lens.id.equals(lens.openId)) {
                    display.setPhysicalCameraId(lens.id);
                    raw.setPhysicalCameraId(lens.id);
                }
                if (Build.VERSION.SDK_INT >= 31 && stream.maximumResolution) {
                    raw.addSensorPixelModeUsed(CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
                    if (stream.previewInMaximumMode) {
                        display.addSensorPixelModeUsed(CaptureRequest.SENSOR_PIXEL_MODE_DEFAULT);
                        display.addSensorPixelModeUsed(CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
                    }
                }
                int sessionType=output.profile==null?SessionConfiguration.SESSION_REGULAR:output.profile.sessionOpMode;
                List<OutputConfiguration> targets=new ArrayList<>(Arrays.asList(display,raw));
                if(lowGainReader!=null){
                    OutputConfiguration low=new OutputConfiguration(lowGainReader.getSurface());
                    if(!lens.id.equals(lens.openId))low.setPhysicalCameraId(lens.id);
                    if(Build.VERSION.SDK_INT>=31&&stream.maximumResolution)
                        low.addSensorPixelModeUsed(CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
                    targets.add(low);
                }
                SessionConfiguration config=new SessionConfiguration(
                        sessionType,targets,r->worker.post(r),callback);
                if(stream.remosaic)config.setInputConfiguration(new InputConfiguration(
                    captureSize.getWidth(),captureSize.getHeight(),ImageFormat.RAW_SENSOR));
                if (output.dcg != null || (output.profile!=null && output.profile.hasSessionParameters())) {
                    CaptureRequest.Builder parameters=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    if(output.dcg!=null)output.dcg.apply(parameters,lens.disableLoficForDcg);
                    else output.profile.apply(parameters,true);
                    config.setSessionParameters(parameters.build());
                }
                if((sessionType!=SessionConfiguration.SESSION_REGULAR||dual!=null) && !device.isSessionConfigurationSupported(config)) {
                    android.util.Log.i("JCam","Camera2 rejected requested session for "+lens.openId+" / "+lens.id);
                    retry.run();
                    return;
                }
                device.createCaptureSession(config);
            }
        }catch(SecurityException e){closeWorker();status("相机会话失败："+e.getMessage(),false);}
        catch(CameraAccessException e){if(e.getReason()==CameraAccessException.CAMERA_ERROR)retry.run();else{closeWorker();status("相机会话失败："+e.getMessage(),false);}}
        catch(RuntimeException e){android.util.Log.w("JCam","Camera2 stream combination rejected",e);retry.run();}
    }
    private <T> void setIfAvailable(CaptureRequest.Builder request,CaptureRequest.Key<T> key,T value){
        if(lens.requestKeys.contains(key))request.set(key,value);
    }
    private CaptureRequest.Builder createRequest(int template) throws CameraAccessException {
        if ((output.dcg != null && output.dcg.hasPhysicalSettings(lens.physicalRequestKeys)) ||
                (output.profile != null && output.profile.hasPhysicalParameters(lens.physicalRequestKeys))) {
            return device.createCaptureRequest(template, Collections.singleton(lens.id));
        }
        return device.createCaptureRequest(template);
    }
    private void apply(CaptureRequest.Builder request){
        if (output.dcg != null) {
            output.dcg.apply(request,lens.disableLoficForDcg);
            output.dcg.applyPhysical(request,lens.id,lens.physicalRequestKeys,lens.disableLoficForDcg);
        }
        if(output.profile!=null){
            output.profile.apply(request,false);
            output.profile.applyPhysical(request,lens.id,lens.physicalRequestKeys);
        }
        setIfAvailable(request,CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
        if(manual&&lens.manual()){
            request.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
            request.set(CaptureRequest.SENSOR_SENSITIVITY,stillIso(iso));
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME,exposure);
        }else{
            if(!lens.manual()){
                Range<Integer> fps=lens.limitedAeFps();
                if(fps!=null)setIfAvailable(request,CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,fps);
            }
            setIfAvailable(request,CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);setIfAvailable(request,CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,ev);
        }
        int[] af=lens.characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if(focusHold!=null)applyFixedFocus(request,focusHold.distance);
        else if(tapFocus!=null)setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,tapFocus.mode);
        else if(has(af,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        else if(has(af,CaptureRequest.CONTROL_AF_MODE_AUTO))setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_AUTO);
        else setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF);
        setIfAvailable(request,CaptureRequest.CONTROL_AF_REGIONS,focusHold!=null||tapFocus==null?null:tapFocus.region);
        if(focusHold==null)setIfAvailable(request,CaptureRequest.LENS_FOCUS_DISTANCE,null);
        if(instant5000K){
            if(!has(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES),CaptureRequest.CONTROL_AWB_MODE_OFF)
                    || !lens.requestKeys.contains(CaptureRequest.COLOR_CORRECTION_GAINS)
                    || !lens.requestKeys.contains(CaptureRequest.COLOR_CORRECTION_TRANSFORM))
                throw new IllegalStateException("此镜头不支持5000K锁定，请在滤镜库关闭");
            if(fixedWhite==null)fixedWhite=InstantWhiteBalance.create(lens.characteristics);
            setIfAvailable(request,CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_OFF);
            setIfAvailable(request,CaptureRequest.CONTROL_AWB_LOCK,false);
            setIfAvailable(request,CaptureRequest.COLOR_CORRECTION_MODE,CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            request.set(CaptureRequest.COLOR_CORRECTION_GAINS,fixedWhite.gains);
            request.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM,fixedWhite.transform);
            if(request==repeating)repeatingUsedInstant5000K=true;
        }else{
            if(request==repeating&&repeatingUsedInstant5000K){
                setIfAvailable(request,CaptureRequest.COLOR_CORRECTION_GAINS,null);
                setIfAvailable(request,CaptureRequest.COLOR_CORRECTION_TRANSFORM,null);
                repeatingUsedInstant5000K=false;
            }
            setIfAvailable(request,CaptureRequest.COLOR_CORRECTION_MODE,CaptureRequest.COLOR_CORRECTION_MODE_FAST);
            setIfAvailable(request,CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_AUTO);
            if(Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))
                setIfAvailable(request,CaptureRequest.CONTROL_AWB_LOCK,!instantStyle&&awbLock);
        }
        if(jpegMode){setIfAvailable(request,CaptureRequest.TONEMAP_MODE,CaptureRequest.TONEMAP_MODE_FAST);setIfAvailable(request,CaptureRequest.CONTROL_ENABLE_ZSL,false);}
        setIfAvailable(request,CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
        int[] shading=lens.characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES);
        boolean disableShading=Build.MODEL.toUpperCase(Locale.ROOT).startsWith("SM-S908B");
        if(disableShading&&has(shading,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_OFF))
            setIfAvailable(request,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_OFF);
        else if(has(shading,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON))setIfAvailable(request,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
    }
    private final CameraCaptureSession.CaptureCallback previewCallback=new CameraCaptureSession.CaptureCallback(){
        @Override public void onCaptureStarted(CameraCaptureSession s,CaptureRequest req,long timestamp,long frameNumber) {
            TapFocus tap=tapFocus;
            if(s!=session || tap==null || req.getTag()!=tap || tap.firstFrame!=Long.MAX_VALUE)return;
            Integer trigger=req.get(CaptureRequest.CONTROL_AF_TRIGGER);
            if(tap.continuous() ? !Objects.equals(trigger,CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                    : Objects.equals(trigger,CaptureRequest.CONTROL_AF_TRIGGER_START))tap.firstFrame=frameNumber;
        }
        public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest req,TotalCaptureResult result){
            if(s!=session)return;
            CaptureResult meter=physicalResult(result);
            if(meter==null)meter=result;
            Rect crop=meter.get(CaptureResult.SCALER_CROP_REGION);
            if(crop!=null&&!crop.isEmpty())focusCrop=crop;
            Integer i=meter.get(CaptureResult.SENSOR_SENSITIVITY);Long t=meter.get(CaptureResult.SENSOR_EXPOSURE_TIME);Float f=meter.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if(jpegMode&&SystemClock.elapsedRealtime()-lastExposureAudit>2000){lastExposureAudit=SystemClock.elapsedRealtime();android.util.Log.i("JCamExposure","PREVIEW iso="+i+" exposureNs="+t+" requested5000K="+instant5000K+" awb="+meter.get(CaptureResult.CONTROL_AWB_MODE)+" gains="+meter.get(CaptureResult.COLOR_CORRECTION_GAINS));}
            Integer ae=req.get(CaptureRequest.CONTROL_AE_MODE);
            Integer compensation=req.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
            boolean exposureMatches=manual || ((ae==null || ae==CaptureRequest.CONTROL_AE_MODE_ON) &&
                    (compensation==null?0:compensation)==ev);
            if(exposureMatches){
                metered=i!=null && i>0 && t!=null && t>0;
                if(i!=null)observedIso=i;
                if(t!=null)observedExposure=t;
                observedFlickerHz = vivoHdrFlickerHz(meter);
            }
            if(f!=null)observedFocus=f;
            Integer lensState=meter.get(CaptureResult.LENS_STATE);
            if(lensState==null)lensState=result.get(CaptureResult.LENS_STATE);
            if(focusHold!=null && req.getTag()==focusHold)observeFocusHold(meter,f,lensState);
            if(tapFocus!=null && req.getTag()==tapFocus && result.getFrameNumber()>=tapFocus.firstFrame) {
                Integer state=meter.get(CaptureResult.CONTROL_AF_STATE);
                if(state==null)state=result.get(CaptureResult.CONTROL_AF_STATE);
                observePointFocus(state,lensState);
            }
            if(!exposureMatches)return;
            if (metered && pendingJsrSfShutterAt != 0) {
                long shutterAt = pendingJsrSfShutterAt;
                pendingJsrSfShutterAt = 0;
                worker.removeCallbacks(jsrSfMeteringTimeout);
                boolean tca=pendingJsrSfTca, artifact=pendingJsrSfArtifact, n7=pendingN7;
                captureAfterFocus(() -> captureJsrSfWorker(shutterAt, tca, artifact, n7));
            }
            if(SystemClock.elapsedRealtime()-lastUi>250){
                lastUi=SystemClock.elapsedRealtime();
                // Preview stays under Camera2 AE; display the exposure the still will use.
                AutoExposure planned=!manual && metered && lens.manual()?autoExposure():null;
                int outIso=planned==null?observedIso:planned.iso;
                long outTime=planned==null?observedExposure:planned.shutterNs;
                float outFocus=observedFocus;
                main.post(()->listener.observed(outIso,outTime,outFocus));
            }
        }
    };
    private void submitPreview() throws CameraAccessException {
        apply(repeating);
        repeating.setTag(focusHold==null?tapFocus:focusHold);
        session.setRepeatingRequest(repeating.build(),previewCallback,worker);
        if(focusHold!=null && !focusHold.submitted) {
            focusHold.submitted=true;
            worker.postDelayed(focusSettleTimeout,1500);
        }
    }
    private void update(){if(!ready||busy||session==null)return;try{submitPreview();}catch(Exception e){status("参数未生效："+e.getMessage(),ready);}}

    void focusAt(Lens selected,float x,float y,float previewAspect,Consumer<PointFocusState> report) {
        worker.post(()->{
            if(!ready || busy || session==null || selected!=lens || shotAfterFocus!=null
                    || pendingJsrSfShutterAt!=0 || n7MeterTimeout!=null) {
                main.post(()->report.accept(PointFocusState.UNAVAILABLE));
                return;
            }
            Rect crop=focusCrop;
            if(crop==null)crop=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            int mode=lens.pointFocusMode();
            if(crop==null || crop.isEmpty() || mode==CaptureRequest.CONTROL_AF_MODE_OFF) {
                Log.i("JCamFocus","Point AF unavailable lens="+lens.id);
                main.post(()->report.accept(PointFocusState.UNAVAILABLE));
                return;
            }
            RectF visible=new RectF(crop);
            float extraWidth=visible.width()-visible.height()*previewAspect;
            if(extraWidth>0)visible.inset(extraWidth/2,0);
            else visible.inset(0,(visible.height()-visible.width()/previewAspect)/2);
            int size=Math.max(1,Math.round(Math.min(visible.width(),visible.height())*.12f));
            int left=Math.max(crop.left,Math.min(crop.right-size,Math.round(visible.left+x*visible.width()-size/2f)));
            int top=Math.max(crop.top,Math.min(crop.bottom-size,Math.round(visible.top+y*visible.height()-size/2f)));
            MeteringRectangle region=new MeteringRectangle(left,top,size,size,MeteringRectangle.METERING_WEIGHT_MAX);
            boolean cancelOldLock=tapFocus!=null && !tapFocus.continuous();
            clearFocus();
            tapFocus=new TapFocus(region,mode,report);
            try {
                apply(repeating);
                repeating.setTag(tapFocus);
                if(tapFocus.continuous()) {
                    // START would lock AF-C. CANCEL restarts passive scanning in the new region.
                    if(lens.requestKeys.contains(CaptureRequest.CONTROL_AF_TRIGGER)) {
                        repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                        session.capture(repeating.build(),previewCallback,worker);
                    }
                } else {
                    CaptureRequest cancel=null;
                    if(cancelOldLock) {
                        repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                        cancel=repeating.build();
                    }
                    repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_START);
                    CaptureRequest start=repeating.build();
                    if(cancel==null)session.capture(start,previewCallback,worker);
                    else session.captureBurst(Arrays.asList(cancel,start),previewCallback,worker);
                }
                setIfAvailable(repeating,CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                submitPreview();
                worker.postDelayed(focusTimeout,2000);
                reportPointFocus(tapFocus,PointFocusState.SEARCHING,null);
                Log.i("JCamFocus","POINT lens="+lens.id+" mode="+mode+" region="+region);
            } catch(CameraAccessException|RuntimeException failure) {
                setIfAvailable(repeating,CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                restorePreviewFocus();
                main.post(()->report.accept(PointFocusState.UNAVAILABLE));
                Log.w("JCamFocus","Could not apply point autofocus",failure);
            }
        });
    }

    private void clearFocus() {
        worker.removeCallbacks(focusTimeout);
        worker.removeCallbacks(focusSettleTimeout);
        tapFocus=null;
        focusHold=null;
    }

    private void restorePreviewFocus() {
        boolean cancel=tapFocus!=null && !tapFocus.continuous();
        clearFocus();
        if(!ready || busy || session==null)return;
        if(!cancel){update();return;}
        try {
            // AUTO-only lenses need an explicit cancel to release the tap lock.
            repeating.setTag(null);
            setIfAvailable(repeating,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_AUTO);
            setIfAvailable(repeating,CaptureRequest.LENS_FOCUS_DISTANCE,null);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(repeating.build(),previewCallback,worker);
        } catch(CameraAccessException|RuntimeException failure) {
            Log.w("JCamFocus","Could not release autofocus",failure);
        } finally {
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            update();
        }
    }

    private void observePointFocus(Integer afState,Integer lensState) {
        TapFocus tap=tapFocus;
        boolean moving=Objects.equals(lensState,CaptureResult.LENS_STATE_MOVING);
        if(tap.continuous()) {
            if(Objects.equals(afState,CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) && !moving) {
                reportPointFocus(tap,PointFocusState.FOCUSED,afState);
                releasePointFocusWait(tap);
            } else if(Objects.equals(afState,CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED) && !moving) {
                reportPointFocus(tap,PointFocusState.UNFOCUSED,afState);
                releasePointFocusWait(tap);
            } else if(tap.state!=PointFocusState.UNFOCUSED || moving
                    || Objects.equals(afState,CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)) {
                reportPointFocus(tap,PointFocusState.SEARCHING,afState);
            }
        } else if(tap.waiting) {
            if(Objects.equals(afState,CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) && !moving) {
                reportPointFocus(tap,PointFocusState.FOCUSED,afState);
                releasePointFocusWait(tap);
            } else if(Objects.equals(afState,CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) {
                pointFocusTimedOut();
            }
        }
    }

    private void reportPointFocus(TapFocus tap,PointFocusState state,Integer afState) {
        if(tap.state==state)return;
        tap.state=state;
        main.post(()->tap.result.accept(state));
        Log.i("JCamFocus","POINT_STATE lens="+lens.id+" state="+state+" af="+afState+" distance="+observedFocus);
    }

    private void pointFocusTimedOut() {
        TapFocus tap=tapFocus;
        if(tap==null)return;
        reportPointFocus(tap,PointFocusState.UNFOCUSED,null);
        if(!tap.continuous())restorePreviewFocus();
        releasePointFocusWait(tap);
    }

    private void releasePointFocusWait(TapFocus tap) {
        if(!tap.waiting && shotAfterFocus==null)return;
        tap.waiting=false;
        worker.removeCallbacks(focusTimeout);
        runShotAfterFocus();
    }

    private void startFocusHold(float distance) {
        worker.removeCallbacks(focusSettleTimeout);
        focusHold=new FocusHold(Math.max(0,Math.min(lens.maxDiopters(),distance)));
        update();
        Log.i("JCamFocus","HOLD lens="+lens.id+" requested="+focusHold.distance);
    }

    private void observeFocusHold(CaptureResult result,Float distance,Integer lensState) {
        FocusHold hold=focusHold;
        if(hold.settled)return;
        Integer mode=result.get(CaptureResult.CONTROL_AF_MODE);
        if((mode!=null && mode!=CaptureResult.CONTROL_AF_MODE_OFF)
                || Objects.equals(lensState,CaptureResult.LENS_STATE_MOVING)) {
            hold.stableFrames=0;
            hold.lastDistance=null;
            return;
        }
        boolean stable=distance==null || (hold.lastDistance!=null && Math.abs(hold.lastDistance-distance)<=.02f);
        hold.stableFrames=stable?hold.stableFrames+1:1;
        hold.lastDistance=distance;
        if(hold.stableFrames<3)return;
        hold.settled=true;
        worker.removeCallbacks(focusSettleTimeout);
        Log.i("JCamFocus","SETTLED lens="+lens.id+" requested="+hold.distance+" actual="+distance+" state="+lensState);
        runShotAfterFocus();
    }

    private void focusDidNotSettle() {
        if(focusHold==null || focusHold.settled)return;
        Log.w("JCamFocus","Focus hold timed out lens="+lens.id+" requested="+focusHold.distance+" actual="+focusHold.lastDistance);
        if(shotAfterFocus!=null) {
            shotAfterFocus=null;
            failN7Capture("镜头尚未稳定，请重试");
            status("镜头尚未稳定，请重试",ready);
        }
    }

    private void runShotAfterFocus() {
        Runnable shot=shotAfterFocus;
        shotAfterFocus=null;
        if(shot!=null)shot.run();
    }

    private void captureAfterFocus(Runnable shot) {
        if(shotAfterFocus!=null)return;
        boolean pointPending=tapFocus!=null && (tapFocus.waiting
                || (tapFocus.continuous() && tapFocus.state==PointFocusState.SEARCHING));
        if(!pointPending && (focusHold==null || focusHold.settled))shot.run();
        else {
            shotAfterFocus=shot;
            if(pointPending && !worker.hasCallbacks(focusTimeout))worker.postDelayed(focusTimeout,1500);
            if(focusHold!=null && !worker.hasCallbacks(focusSettleTimeout))worker.postDelayed(focusSettleTimeout,1500);
        }
    }

    private void applyFixedFocus(CaptureRequest.Builder request,float diopters) {
        setIfAvailable(request,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF);
        setIfAvailable(request,CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
        setIfAvailable(request,CaptureRequest.CONTROL_AF_REGIONS,null);
        request.set(CaptureRequest.LENS_FOCUS_DISTANCE,diopters);
    }

    private void applyCaptureFocus(CaptureRequest.Builder request,float distance) {
        // Freeze the settled preview distance only on capture requests, not the AF-C preview.
        if(focusHold==null && (tapFocus==null || tapFocus.continuous()) && lens.maxDiopters()>0)
            applyFixedFocus(request,distance);
    }
    void manualExposure(boolean on,int requestedIso,long requestedTime){worker.post(()->{
        if(lens==null||busy)return;
        if(manual&&!on)metered=false;
        manual=on&&lens.manual();
        Range<Integer> ir=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> tr=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        iso=ir==null?requestedIso:ir.clamp(requestedIso);
        exposure=Math.min(lens.maxShutter(),tr==null?requestedTime:tr.clamp(requestedTime));
        update();
    });}
    void setMeteringOptions(ExposureMetering mode, boolean baseIso) {
        worker.post(()->{
            if(busy)return;
            meteringMode=mode;
            forceBaseIso=baseIso;
            update();
        });
    }
    void setEv(int index){worker.post(()->{if(lens==null)return;Range<Integer> r=lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);int next=r==null?0:r.clamp(index);if(next!=ev)metered=false;ev=next;update();});}
    void setFocus(boolean manual,float diopters){worker.post(()->{
        if(lens==null)return;
        if(manual && lens.maxDiopters()>0){clearFocus();startFocusHold(diopters);}
        else {restorePreviewFocus();runShotAfterFocus();}
    });}
    void setInstantWhiteBalance(boolean active,boolean locked) {
        worker.post(() -> {
            if (instantStyle==active && instant5000K==locked) return;
            instantStyle=active;
            instant5000K=locked;
            fixedWhite = null;
            update();
            Log.i("JCamWB", "instant="+active+" 5000K="+locked);
        });
    }
    void lockAwb(boolean locked){worker.post(()->{awbLock=locked;update();});}
    private JsrSfBurst sfBurst;
    private VivoHdrBurst vivoHdrBurst;
    private VivoHdrMetering vivoHdrMetering;
    private VivoHdrTuning vivoHdrCalibration;
    private boolean publishingBurst;
    private CaptureStyles.Shot captureStyle;
    private long latestCaptureTimestamp;
    private static final String BASE_ISO_UNAVAILABLE="当前镜头未提供可用的最低模拟 ISO，未拍摄";
    private static final String BURST_METERING_UNAVAILABLE="RAW 高光测光仅适用于单帧 RAW 和 JSR N7；请切换系统自动";
    private static final String BASE_ISO_MISMATCH="相机未返回指定的 ISO，未保存";

    private int stillIso(int plannedIso) {
        int fixed=forceBaseIso?lens.baseIso():0;
        return fixed>0?fixed:plannedIso;
    }

    private boolean actualBaseIso(CaptureResult result) {
        return !forceBaseIso || Objects.equals(result.get(CaptureResult.SENSOR_SENSITIVITY),lens.baseIso());
    }

    private String burstMeteringBlock(boolean n7) {
        if (forceBaseIso && lens.baseIso()==0) return BASE_ISO_UNAVAILABLE;
        if (meteringMode==ExposureMetering.STANDARD) return null;
        if (!n7) return BURST_METERING_UNAVAILABLE;
        return manual?"RAW 高光测光需要自动曝光，请先恢复自动":null;
    }
    private boolean canStartExposure(){
        if(!ready||busy||session==null)return false;
        if(forceBaseIso&&lens.baseIso()==0){status(BASE_ISO_UNAVAILABLE,true);return false;}
        if(lens.manual()&&!manual&&!metered){status("等待自动测光，请再按一次快门",true);return false;}
        return true;
    }
    private AutoExposure autoExposure(){
        Range<Long> shutterRange=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isoRange=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        long limit=forceBaseIso?Math.max(lens.autoShutterLimitNs(),lens.maxShutter()):lens.autoShutterLimitNs();
        return AutoExposure.fromMeter(observedExposure, observedIso, limit,
                shutterRange.getLower(), shutterRange.getUpper(), isoRange.getLower(), stillIso(isoRange.getUpper()));
    }
    private long applyStillExposure(CaptureRequest.Builder request){
        return applyStillExposure(request, manual?null:autoExposure());
    }
    private long applyStillExposure(CaptureRequest.Builder request, AutoExposure planned){
        long shutter=manual?exposure:planned.shutterNs;
        int sensitivity=stillIso(manual?iso:planned.iso);
        request.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
        request.set(CaptureRequest.SENSOR_EXPOSURE_TIME,shutter);
        request.set(CaptureRequest.SENSOR_SENSITIVITY,sensitivity);
        if(planned!=null)Log.i("JCamExposure","AUTO_STILL lens="+lens.id+" equivalentMm="+lens.equivalent+
                " limitNs="+lens.autoShutterLimitNs()+" meterNs="+observedExposure+" meterIso="+observedIso+
                " requestedNs="+shutter+" requestedIso="+sensitivity);
        return shutter;
    }
    void capture(CaptureStyles.Shot style) {
        worker.post(() -> captureAfterFocus(() -> { if (canStartExposure()) captureOne(style); }));
    }

    void captureVivoHdr() {
        captureVivoHdr(false);
    }

    void captureVivoHdr(boolean superRaw) {
        long shutterAt = SystemClock.elapsedRealtime();
        worker.post(() -> captureAfterFocus(() -> captureVivoHdrWorker(superRaw, false, shutterAt, null)));
    }

    void captureNight(Consumer<String> blocked) {
        long shutterAt = SystemClock.elapsedRealtime();
        worker.post(() -> {
            if (shotAfterFocus != null) {
                main.post(() -> blocked.accept("正在对焦，已安排拍摄"));
                return;
            }
            captureAfterFocus(() -> captureVivoHdrWorker(false, true, shutterAt, blocked));
        });
    }

    private static final class VivoHdrMetering {
        final CaptureRequest.Builder request;
        final VivoHdrSchedule.Sensor sensor;
        final long discardThrough;
        final int sensorRole;
        final long shutterAt;
        Image image;
        CaptureResult result;
        long timestamp;

        VivoHdrMetering(CaptureRequest.Builder request, VivoHdrSchedule.Sensor sensor,
                        long discardThrough, int sensorRole, long shutterAt) {
            this.request = request;
            this.sensor = sensor;
            this.discardThrough = discardThrough;
            this.sensorRole = sensorRole;
            this.shutterAt = shutterAt;
        }

        void accept(Image incoming) {
            long time = incoming.getTimestamp();
            if (time <= discardThrough || timestamp != 0 && time != timestamp) {
                incoming.close();
                return;
            }
            closeImage();
            image = incoming;
        }

        void closeImage() {
            if (image != null) image.close();
            image = null;
        }
    }

    /** Camera2 bracket for AIHDR and the experimental RAWBRP CFA processor. */
    private String nightCaptureBlockReason() {
        if (!ready || session == null) return "相机正在准备，请稍后再试";
        if (busy) return "相机正在拍摄，请稍后再按快门";
        if (burstWriting) return "上一组 RAW 正在合成，请稍后再拍";
        if (!nightAvailable) return "当前镜头的 RAW 会话不支持夜景";
        String meteringBlock=burstMeteringBlock(false);
        if (meteringBlock!=null) return meteringBlock;
        if (lens.manual() && !manual && !metered) return "夜景正在自动测光，请稍后再按快门";
        return null;
    }

    private void captureVivoHdrWorker(boolean superRaw, boolean night, long shutterAt, Consumer<String> blocked) {
        final String modeName = VivoHdrBurst.modeName(superRaw, night);
        if (night) {
            String reason = nightCaptureBlockReason();
            if (reason != null) {
                main.post(() -> blocked.accept(reason));
                return;
            }
        } else if (!canStartExposure()) {
            return;
        } else if (burstMeteringBlock(false)!=null) {
            status(burstMeteringBlock(false),true);
            return;
        } else if (!vivoHdrAvailable || burstWriting) {
            status(vivoHdrAvailable ? "上一组 RAW 正在合成" : "当前镜头不支持 " + modeName + " 连拍", true);
            return;
        }
        try {
            AutoExposure planned = manual ? null : autoExposure();
            long baseTime = manual ? exposure : planned.shutterNs;
            int baseIso = stillIso(manual ? iso : planned.iso);
            Range<Integer> gainRange = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> timeRange = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            long shutterLimit = lens.maxShutter();
            if (baseTime > shutterLimit) {
                baseIso = gainRange.clamp((int) Math.min(Integer.MAX_VALUE,
                        Math.round((double) baseIso * baseTime / shutterLimit)));
                baseTime = shutterLimit;
            }
            VivoHdrSchedule.Sensor sensor = new VivoHdrSchedule.Sensor(timeRange.getLower(), shutterLimit,
                    gainRange.getLower() / 50f, gainRange.getUpper(), Math.max(minBurstFrameDuration, baseTime), 1, 1);
            Lens mainLens = lenses.get(CameraCatalog.main(lenses));
            int tuningSensor = lens.frontFacing ? 3 : lens == mainLens ? 0 :
                    lens.equivalent < mainLens.equivalent ? 1 : 2;
            CaptureRequest.Builder request = createRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(reader.getSurface());
            apply(request);
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            applyCaptureFocus(request,observedFocus);
            if (Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))
                setIfAvailable(request, CaptureRequest.CONTROL_AWB_LOCK, true);
            if (night) {
                int[] markers = new int[VivoNight.FRAME_COUNT];
                VivoHdrSchedule.CameraExposure shot = new VivoHdrSchedule.CameraExposure(
                        timeRange.clamp(baseTime), gainRange.clamp(baseIso));
                VivoHdrSchedule.CameraExposure[] exposures = new VivoHdrSchedule.CameraExposure[markers.length];
                Arrays.fill(exposures, shot);
                Log.i("JCamVivoHdr", "NIGHT_SUBMITTED count=" + markers.length + " ns=" + shot.timeNs + " iso=" + shot.iso);
                submitVivoHdrRequests(request, markers, exposures, false, true, shutterAt);
                return;
            }
            if (!manual && !superRaw) {
                beginVivoHdrMetering(request, sensor, tuningSensor, baseTime, baseIso, shutterAt);
                return;
            }
            VivoHdrSchedule.Frame preview = new VivoHdrSchedule.Frame(baseTime, baseIso / 50f, baseTime * (baseIso / 50f));
            if (metered && (!superRaw || !manual)) {
                float gain = observedIso / 50f;
                preview = new VivoHdrSchedule.Frame(observedExposure, gain, observedExposure * gain);
            }
            int[] markers = vivoHdrMarkers(tuningSensor, preview.gain);
            submitVivoHdrBurst(request, sensor, manual ? baseTime : 0, manual ? baseIso : 0,
                    preview, markers, null, superRaw, metered ? observedFlickerHz : 0, shutterAt);
        } catch (Exception error) {
            String message = modeName + " 连拍失败：" + error.getMessage();
            failCapture(message);
            if (night) main.post(() -> blocked.accept(message));
        }
    }

    private int[] vivoHdrMarkers(int tuningSensor, float gain) {
        VivoHdrFramePolicy.Decision decision = VivoHdrFramePolicy.select(
                tuningSensor, VivoHdrFramePolicy.SCENE_HDR, gain, 1f, 0, 0, 0, 0);
        VivoHdrSchedule.FrameMarkers schedule = decision.markers(0, false, false, 0);
        // Camera2 cannot supply the original forward-frame queue.
        if (schedule.forward != 0)
            schedule = VivoHdrSchedule.frameMarkers(1, 0, 0, 4, 1, 1, false, false, 0);
        return schedule.backward;
    }

    private void beginVivoHdrMetering(CaptureRequest.Builder request, VivoHdrSchedule.Sensor sensor,
                                      int sensorRole, long exposureNs, int sensitivity, long shutterAt)
            throws CameraAccessException {
        VivoHdrMetering metering = new VivoHdrMetering(request, sensor, latestCaptureTimestamp, sensorRole, shutterAt);
        vivoHdrMetering = metering;
        busy = true;
        applyVivoHdrExposure(request, exposureNs, sensitivity);
        session.capture(request.build(), new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long timestamp, long number) {
                if (s == session && vivoHdrMetering == metering) {
                    metering.timestamp = timestamp;
                    latestCaptureTimestamp = Math.max(latestCaptureTimestamp, timestamp);
                }
            }

            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
                if (s != session || vivoHdrMetering != metering) return;
                metering.result = physicalResult(result);
                if (metering.result == null) {
                    failCapture("AIHDR 缺少测光 RAW 的传感器数据");
                    return;
                }
                finishVivoHdrMetering();
            }

            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                if (s == session && vivoHdrMetering == metering) failCapture("AIHDR 测光中断");
            }

            @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest req, Surface target, long number) {
                if (s == session && vivoHdrMetering == metering) failCapture("AIHDR 缺少测光 RAW");
            }

            @Override public void onCaptureSequenceAborted(CameraCaptureSession s, int sequenceId) {
                if (s == session && vivoHdrMetering == metering) failCapture("AIHDR 测光已中止");
            }
        }, worker);
        worker.postDelayed(captureTimeout, 4000);
        status("AIHDR 正在测光", false);
    }

    private void finishVivoHdrMetering() {
        VivoHdrMetering meter = vivoHdrMetering;
        if (meter.image == null || meter.result == null) return;
        Long timestamp = meter.result.get(CaptureResult.SENSOR_TIMESTAMP);
        if (timestamp == null || timestamp <= meter.discardThrough) {
            failCapture("AIHDR 测光 RAW 缺少有效时间戳");
            return;
        }
        if (meter.image.getTimestamp() != timestamp) {
            meter.closeImage();
            return;
        }
        worker.removeCallbacks(captureTimeout);
        CaptureResult result = meter.result;
        Long time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if (time == null || iso == null || time <= 0 || iso <= 0) {
            failCapture("AIHDR 测光 RAW 缺少有效曝光");
            return;
        }
        if (!actualBaseIso(result)) { failCapture(BASE_ISO_MISMATCH); return; }
        long started = SystemClock.elapsedRealtime();
        try {
            VivoHdrMeter.Stats stats = VivoHdrMeter.sample(meter.image, lens.characteristics, result);
            meter.closeImage();
            if (vivoHdrCalibration == null)
                vivoHdrCalibration = VivoAihdr.loadCalibration(context, VivoHdrMeter.calibration(meter.sensorRole));
            VivoHdrSchedule.Frame preview = new VivoHdrSchedule.Frame(time, iso / 50f, time * (iso / 50f));
            int[] markers = vivoHdrMarkers(meter.sensorRole, preview.gain);
            boolean separateFar = false;
            for (int marker : markers) separateFar |= marker == -200;
            int hz = vivoHdrFlickerHz(result);
            float lux = vivoHdrLux(result);
            VivoHdrMeter.Decision decision = VivoHdrMeter.calculate(vivoHdrCalibration, stats, lux, preview,
                    meter.sensor, hz, separateFar);
            Log.i("JCamVivoHdr", "AUTO_HDR lens=" + lens.id + " elapsedMs="
                    + (SystemClock.elapsedRealtime() - started) + " lux=" + lux + " clipped=" + decision.scene.overexposed
                    + " safeEv=" + decision.scene.safeEv + " negativeEv=" + decision.scene.negativeOffset);
            vivoHdrMetering = null;
            latestCaptureTimestamp = Math.max(latestCaptureTimestamp, timestamp);
            submitVivoHdrBurst(meter.request, meter.sensor, 0, 0, preview, markers, decision.bracket.slots(),
                    false, hz, meter.shutterAt);
        } catch (Exception error) {
            failCapture("AIHDR 自动曝光失败：" + error.getMessage());
        }
    }

    private static int vivoHdrFlickerHz(CaptureResult result) {
        Integer flicker = result.get(CaptureResult.STATISTICS_SCENE_FLICKER);
        if (Objects.equals(flicker, CaptureResult.STATISTICS_SCENE_FLICKER_50HZ)) return 50;
        if (Objects.equals(flicker, CaptureResult.STATISTICS_SCENE_FLICKER_60HZ)) return 60;
        return 0;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static float vivoHdrLux(CaptureResult result) {
        for (CaptureResult.Key<?> key : result.getKeys()) {
            String name = key.getName();
            if (!name.equals("org.quic.camera2.statsconfigs.AECLuxIndex") && !name.equals("com.xiaomi.mivi2.luxIndex"))
                continue;
            Object value = result.get((CaptureResult.Key) key);
            float lux = value instanceof Number ? ((Number) value).floatValue()
                    : value instanceof float[] && ((float[]) value).length > 0 ? ((float[]) value)[0] : Float.NaN;
            if (Float.isFinite(lux)) return lux;
        }
        return Float.NaN;
    }

    private void applyVivoHdrExposure(CaptureRequest.Builder request, long time, int sensitivity) {
        request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time);
        request.set(CaptureRequest.SENSOR_SENSITIVITY, sensitivity);
        if (minBurstFrameDuration > 0)
            setIfAvailable(request, CaptureRequest.SENSOR_FRAME_DURATION, Math.max(minBurstFrameDuration, time));
    }

    private void submitVivoHdrBurst(CaptureRequest.Builder request, VivoHdrSchedule.Sensor sensor,
                                   long shutterNs, int iso, VivoHdrSchedule.Frame preview, int[] scheduled,
                                   VivoHdrSchedule.Slot[] automatic, boolean superRaw, int flickerHz, long shutterAt)
            throws Exception {
        Range<Integer> gainRange = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        VivoHdrSchedule.CameraExposure[] projected = automatic == null
                ? VivoHdrSchedule.projectProRawCapture(scheduled, preview, shutterNs, iso, sensor, gainRange.getLower())
                : VivoHdrSchedule.projectBracket(scheduled, preview, automatic, sensor, gainRange.getLower());
        VivoHdrSchedule.applyCamera2PreviewEcho(scheduled, projected, preview, sensor, gainRange.getLower(), flickerHz);
        if (automatic != null) {
            StringBuilder summary = new StringBuilder();
            for (int i = 0; i < scheduled.length; i++) {
                VivoHdrSchedule.CameraExposure shot = projected[i];
                if (shot != null) summary.append(' ').append(scheduled[i]).append(':').append(shot.timeNs)
                        .append("ns@").append(shot.iso);
            }
            Log.i("JCamVivoHdr", "AUTO_BRACKET" + summary);
        }
        submitVivoHdrRequests(request, scheduled, projected, superRaw, false, shutterAt);
    }

    private void submitVivoHdrRequests(CaptureRequest.Builder request, int[] scheduled,
            VivoHdrSchedule.CameraExposure[] exposures, boolean superRaw, boolean night, long shutterAt) throws Exception {
        final String modeName = VivoHdrBurst.modeName(superRaw, night);
        int[] accepted = new int[scheduled.length];
        int acceptedCount = 0;
        List<CaptureRequest> requests = new ArrayList<>(scheduled.length);
        int fixedIso = forceBaseIso ? lens.baseIso() : 0;
        Range<Long> times = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        for (int i = 0; i < scheduled.length; i++) {
            int marker = scheduled[i];
            VivoHdrSchedule.CameraExposure shot = exposures[i];
            if (shot == null) continue;
            long time = fixedIso > 0 ? AutoExposure.shutterAtIso(shot.timeNs, shot.iso, fixedIso,
                    times.getLower(), lens.maxShutter()) : shot.timeNs;
            applyVivoHdrExposure(request, time, fixedIso > 0 ? fixedIso : shot.iso);
            request.setTag(acceptedCount);
            accepted[acceptedCount++] = marker;
            requests.add(request.build());
        }
        int[] markers = Arrays.copyOf(accepted, acceptedCount);
        VivoHdrBurst batch = new VivoHdrBurst(context, lens.characteristics, rawOrientation(),
                latestCaptureTimestamp, markers, superRaw, night, shutterAt, requests);
        vivoHdrBurst = batch;
        busy = true;
        session.captureBurst(requests, new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest request, long timestamp, long frameNumber) {
                if (s == session) latestCaptureTimestamp = Math.max(latestCaptureTimestamp, timestamp);
            }
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
                if (s != session || vivoHdrBurst != batch) return;
                CaptureResult actual = physicalResult(result);
                if (actual == null) {
                    failCapture(modeName + " 缺少物理传感器结果");
                    return;
                }
                if (!actualBaseIso(actual)) {
                    vivoHdrBurst = null; // Do not recover a burst that failed the strict ISO lock.
                    batch.close();
                    try { s.abortCaptures(); } catch (CameraAccessException | IllegalStateException ignored) {}
                    failCapture(BASE_ISO_MISMATCH);
                    return;
                }
                try {
                    batch.result((Integer) request.getTag(), actual);
                    finishVivoHdrIfReady();
                } catch (java.io.IOException error) {
                    failCapture(modeName + " 连拍失败：" + error.getMessage());
                }
            }
            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request, CaptureFailure failure) {
                if (s == session && vivoHdrBurst == batch) failCapture(modeName + " 连拍中断");
            }
            @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest request, Surface target, long frameNumber) {
                if (s == session && vivoHdrBurst == batch) failCapture(modeName + " 缺少 RAW 帧");
            }
            @Override public void onCaptureSequenceAborted(CameraCaptureSession s, int sequenceId) {
                if (s == session && vivoHdrBurst == batch) failCapture(modeName + " 连拍已中止");
            }
        }, worker);
        worker.postDelayed(captureTimeout, 20000);
        status(modeName + " 正在连拍 " + markers.length + " 张 RAW", false);
    }

    private void finishVivoHdrIfReady() {
        VivoHdrBurst batch = vivoHdrBurst;
        if (batch == null || batch.received != batch.frames.length) return;
        final String modeName = VivoHdrBurst.modeName(batch.superRaw, batch.night);
        vivoHdrBurst = null;
        worker.removeCallbacks(captureTimeout);
        busy = false;
        burstWriting = true;
        int token = generation;
        status(modeName + " 后台合成 RAW", ready);
        update();
        burstWriter.execute(() -> {
            RawStore.Saved last = null;
            String message;
            try {
                last = VivoHdrProcessor.merge(context, batch);
                message = modeName + " · DNG 和 JPEG 已保存";
            } catch (Exception error) {
                Log.w("JCamVivoHdr", "HDR fusion failed", error);
                try {
                    last = VivoHdrProcessor.recover(context, batch);
                    message = last == null ? modeName + " 合成失败" : modeName + " 合成失败 · 已保留 RAW 原片";
                } catch (Exception recovery) {
                    Log.w("JCamVivoHdr", "HDR source recovery", recovery);
                    message = modeName + " 原片保存失败";
                }
            } finally {
                batch.close();
                burstWriting = false;
            }
            RawStore.Saved saved = last;
            String finalStatus = message;
            worker.post(() -> {
                if (saved != null) main.post(() -> listener.burstSaved(saved.uri));
                if (token == generation && !busy) status(finalStatus, ready);
            });
        });
    }

    void captureJsrSf(long shutterAt, boolean tca, boolean artifact) {
        worker.post(() -> captureAfterFocus(() -> captureJsrSfWorker(shutterAt, tca, artifact, false)));
    }

    void captureN7(long shutterAt) {
        worker.post(() -> {
            if (n7CapturePending) return;
            n7CapturePending = true;
            if (shotAfterFocus != null) {
                failN7Capture("相机正在准备上一张，请重试");
                return;
            }
            captureAfterFocus(() -> captureJsrSfWorker(shutterAt, false, false, true));
        });
    }

    private void failN7Capture(String message) {
        if (!n7CapturePending) return;
        n7CapturePending = false;
        main.post(() -> listener.n7Finished(message, null));
    }

    private void captureJsrSfWorker(long shutterAt, boolean tca, boolean artifact, boolean n7) {
        String mode = n7 ? "N7 V5" : "JSR-SF";
        if (!ready || busy || session == null || pendingJsrSfShutterAt != 0 || n7MeterTimeout != null) {
            if (n7) failN7Capture("相机还未就绪，请重试");
            return;
        }
        String meteringBlock=burstMeteringBlock(n7);
        if (meteringBlock!=null) {
            if (n7) failN7Capture(meteringBlock);
            status(meteringBlock,true);
            return;
        }
        if (!(n7 ? n7Available : jsrSfAvailable)) {
            if (n7) failN7Capture("当前 RAW 输出不支持 N7 连拍");
            status("当前镜头的 RAW 不支持 JSR-SF 连拍", true);
            return;
        }
        if (burstWriting) {
            if (n7) failN7Capture("正在保存上一组连拍");
            status("正在保存上一组连拍", true);
            return;
        }
        if (!manual && !metered) {
            pendingJsrSfShutterAt = shutterAt;
            pendingJsrSfTca = tca;
            pendingJsrSfArtifact = artifact;
            pendingN7 = n7;
            worker.postDelayed(jsrSfMeteringTimeout, 2000);
            status(mode+" 正在测光", false);
            return;
        }
        if (!canStartExposure()) {
            if (n7) failN7Capture("相机还未就绪，请重试");
            return;
        }
        if (n7 && meteringMode!=ExposureMetering.STANDARD) {
            busy = true;
            beginHighlightCapture(shutterAt);
        } else if (n7 && !manual && previewSurface != null && previewReadback.compareAndSet(false, true)) {
            meterN7Highlights(shutterAt);
        } else {
            submitJsrSfBurst(shutterAt, tca, artifact, n7, 1.0, null);
        }
    }

    private void meterN7Highlights(long shutterAt) {
        final Surface source = previewSurface;
        final CameraCaptureSession meteredSession = session;
        final int meteredEv = ev;
        final Runnable timeout = () -> finishN7Metering(meteredSession, shutterAt, 1.0);
        n7MeterTimeout = timeout;
        worker.postDelayed(timeout, 60);
        previewMeter.execute(() -> {
            final Bitmap snapshot = Bitmap.createBitmap(96, 72, Bitmap.Config.ARGB_8888);
            try {
                PixelCopy.request(source, snapshot, result -> {
                    previewReadback.set(false);
                    try {
                        if (n7MeterTimeout != timeout) return;
                        double scale = 1.0;
                        if (result == PixelCopy.SUCCESS && meteredEv == ev) {
                            int width = snapshot.getWidth(), height = snapshot.getHeight();
                            int[] pixels = new int[width * height];
                            snapshot.getPixels(pixels, 0, width, 0, 0, width, height);
                            scale = AutoExposure.n7HighlightScale(pixels);
                        }
                        finishN7Metering(meteredSession, shutterAt, scale);
                    } finally {
                        snapshot.recycle();
                    }
                }, worker);
            } catch (IllegalArgumentException e) {
                snapshot.recycle();
                previewReadback.set(false);
                worker.post(() -> { if (n7MeterTimeout == timeout) timeout.run(); });
            }
        });
    }

    private void finishN7Metering(CameraCaptureSession meteredSession, long shutterAt, double scale) {
        worker.removeCallbacks(n7MeterTimeout);
        n7MeterTimeout = null;
        if (session == meteredSession && canStartExposure())
            captureAfterFocus(() -> submitJsrSfBurst(shutterAt, false, false, true, scale, null));
        else failN7Capture("N7 测光中断，请重试");
    }

    private void submitJsrSfBurst(long shutterAt, boolean tca, boolean artifact, boolean n7, double highlightScale,
                                  JsrSfBurst.N7MeteredExposure rawMetering) {
        String mode = n7 ? "N7 V5" : "JSR-SF";
        String meteringBlock=burstMeteringBlock(n7);
        if (meteringBlock!=null) { failCapture(meteringBlock); return; }
        try {
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(reader.getSurface());
            apply(request);
            AutoExposure n7Untrimmed = null;
            long exposureNs;
            if (rawMetering != null) {
                // Replay the accepted request, not the HAL's rounded exposure as a new request.
                exposureNs = applyStillExposure(request, rawMetering.requested);
            } else if (n7 && !manual) {
                AutoExposure base = autoExposure();
                Range<Long> shutterRange = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
                Range<Integer> isoRange = lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                AutoExposure exposure = base.recoverN7Underexposure(observedExposure, observedIso,
                        lens.maxShutter(), stillIso(isoRange.getUpper()));
                AutoExposure planned = exposure.withHighlightHeadroom(highlightScale, shutterRange.getLower(), isoRange.getLower());
                if (exposure.ratioTo(planned.shutterNs, planned.iso) > 1.0) n7Untrimmed = exposure;
                exposureNs = applyStillExposure(request, planned);
                Log.i("JCamExposure", "N7 highlightScale=" + highlightScale
                        + " baseNs=" + base.shutterNs + " baseIso=" + base.iso + " recoveredNs=" + exposure.shutterNs);
            } else {
                exposureNs = applyStillExposure(request);
            }
            if (minBurstFrameDuration > 0) {
                setIfAvailable(request, CaptureRequest.SENSOR_FRAME_DURATION, Math.max(minBurstFrameDuration, exposureNs));
            }
            applyCaptureFocus(request,rawMetering==null?observedFocus:rawMetering.focusDistance);
            if (Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) {
                setIfAvailable(request, CaptureRequest.CONTROL_AWB_LOCK, true);
            }
            int count = n7 ? JsrSfBurst.N7_FRAME_COUNT : JsrSfBurst.FRAME_COUNT;
            List<CaptureRequest> requests = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                request.setTag(i);
                requests.add(request.build());
            }
            File spool = n7 ? JsrSfBurst.prepareSpool(context.getCacheDir(), activeStream.format,
                reader.getWidth(), reader.getHeight()) : null;
            JsrSfBurst batch = new JsrSfBurst(lens.characteristics, rawOrientation(), shutterAt, latestCaptureTimestamp,
                tca, artifact, n7, spool);
            batch.n7MeteredExposure = rawMetering;
            batch.n7UntrimmedExposure = n7Untrimmed;
            if (n7 && !manual) {
                android.util.Rational step = lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                batch.n7AutoEv = rawMetering != null || step == null || !step.isFinite() ? 0.0 : ev * step.doubleValue();
            }
            sfBurst = batch;
            busy = true;
            batch.submittedAt = SystemClock.elapsedRealtimeNanos();
            session.captureBurst(requests, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long timestamp, long frameNumber) {
                    if (s != session) return;
                    latestCaptureTimestamp = Math.max(latestCaptureTimestamp, timestamp);
                    if (sfBurst == batch && batch.firstStartedAt == 0) batch.firstStartedAt = SystemClock.elapsedRealtimeNanos();
                }

                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
                    if (s != session || sfBurst != batch) return;
                    CaptureResult actual = physicalResult(result);
                    if (actual == null) {
                        failCapture("JSR-SF 缺少物理传感器拍摄结果");
                        return;
                    }
                    if (!actualBaseIso(actual)) { failCapture(BASE_ISO_MISMATCH); return; }
                    if (rawMetering != null && (!Objects.equals(actual.get(CaptureResult.SENSOR_EXPOSURE_TIME), rawMetering.actual.shutterNs)
                            || !Objects.equals(actual.get(CaptureResult.SENSOR_SENSITIVITY), rawMetering.actual.iso))) {
                        failCapture("N7 连拍曝光与 RAW 测光结果不一致，未保存");
                        return;
                    }
                    try {
                        int before = batch.received;
                        int index=(Integer)req.getTag();
                        if(n7 && (index==0 || index==count-1))Log.i("JCamFocus","BURST lens="+lens.id+" frame="+index
                                +" requested="+req.get(CaptureRequest.LENS_FOCUS_DISTANCE)
                                +" actual="+actual.get(CaptureResult.LENS_FOCUS_DISTANCE)
                                +" mode="+actual.get(CaptureResult.CONTROL_AF_MODE)+" af="+actual.get(CaptureResult.CONTROL_AF_STATE)
                                +" state="+actual.get(CaptureResult.LENS_STATE));
                        batch.result(index, actual);
                        reportN7CaptureProgress(batch, before);
                        finishJsrSfIfReady();
                    } catch (java.io.IOException e) {
                        failCapture("JSR-SF 连拍失败：" + e.getMessage());
                    }
                }

                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    if (s == session && sfBurst == batch) failCapture("JSR-SF 连拍中断，请重试");
                }

                @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest req, Surface target, long frameNumber) {
                    if (s == session && sfBurst == batch) failCapture("JSR-SF 缺少 RAW 帧，请重试");
                }

                @Override public void onCaptureSequenceAborted(CameraCaptureSession s, int sequenceId) {
                    if (s == session && sfBurst == batch) failCapture("JSR-SF 连拍已中止");
                }
            }, worker);
            worker.postDelayed(captureTimeout, 20000);
            status(mode+" 正在连拍 "+count+" 张 RAW", false);
        } catch (Exception e) {
            failCapture("JSR-SF 连拍失败：" + e.getMessage());
        }
    }

    private void reportN7CaptureProgress(JsrSfBurst batch, int before) {
        int captured = batch.received;
        if (batch.n7 && captured != before) main.post(() -> listener.n7CaptureProgress(captured));
    }

    private void finishJsrSfIfReady() {
        JsrSfBurst batch = sfBurst;
        if (batch == null || batch.received != batch.frames.length) return;
        sfBurst = null;
        publishingBurst = !batch.n7;
        burstWriting = true;
        worker.removeCallbacks(captureTimeout);
        int token = generation;
        long capturedAt = SystemClock.elapsedRealtimeNanos();
        if (batch.n7) {
            n7CapturePending = false;
            busy = false;
            main.post(() -> listener.n7Progress(0, 0));
            status("准备就绪", ready);
            update();
            writeN7Burst(batch, capturedAt);
            return;
        }
        String logTag = "JCamJsrSf";
        status("JSR-SF 正在合成 RAW", false);
        burstWriter.execute(() -> {
            RawStore.Saved last = null;
            String message;
            final boolean equal = batch.equalExposure();
            try {
                if (equal) {
                    last = JsrSfProcessor.merge(context, batch);
                    message = batch.artifact ? "JSR-SF · 去伪影与未去伪影的 DNG 和 JPEG 已保存" : "JSR-SF · 2× DNG 和 JPEG 已保存";
                } else {
                    for (int i = 0; i < batch.frames.length; i++) last = RawStore.writeBurstFrame(context, batch, i);
                    message = "实测曝光不一致 · 已保留连拍原片";
                }
            } catch (Exception error) {
                Log.w(logTag, "Burst processing", error);
                message = "JSR-SF 融合失败 · 已保留连拍原片";
                if (equal) {
                    try {
                        for (int i = 0; i < batch.frames.length; i++) last = RawStore.writeBurstFrame(context, batch, i);
                    } catch (Exception fallback) {
                        Log.w(logTag, "Burst source recovery", fallback);
                        message = "JSR-SF 连拍原片保存失败";
                    }
                } else message = "JSR-SF 连拍原片保存失败";
            } finally {
                batch.close();
                Arrays.fill(batch.frames, null);
                burstWriting = false;
            }
            try {
                JSONObject metrics = new JSONObject()
                    .put("frames", batch.received).put("equalExposure", equal)
                    .put("tca", batch.tca).put("advancedArtifact", batch.artifact)
                    .put("shutterToRequestMs", (batch.submittedAt - batch.shutterAt) / 1e6)
                    .put("shutterToFirstCaptureCallbackMs", batch.firstStartedAt == 0 ? JSONObject.NULL : (batch.firstStartedAt - batch.shutterAt) / 1e6)
                    .put("firstToLastSensorFrameMs", (batch.timestamps[batch.frames.length - 1] - batch.timestamps[0]) / 1e6)
                    .put("shutterToAllRawBuffersMs", (capturedAt - batch.shutterAt) / 1e6)
                    .put("shutterToDngSavedMs", (SystemClock.elapsedRealtimeNanos() - batch.shutterAt) / 1e6);
                Log.i(logTag, metrics.toString());
                RawStore.audit(context, "jsr-sf-capture.json", metrics);
            } catch (Exception error) { Log.w("JCamJsrSf", "Capture metrics", error); }
            RawStore.Saved saved = last;
            String finalStatus = message;
            worker.post(() -> {
                if (token != generation) return;
                publishingBurst = false;
                busy = false;
                if (saved != null) main.post(() -> listener.burstSaved(saved.uri));
                status(finalStatus, ready);
                update();
            });
        });
    }

    private void writeN7Burst(JsrSfBurst batch, long capturedAt) {
        final String tag = "JCamN7";
        burstWriter.execute(() -> {
            int selectedCount = 0;
            boolean equal = false;
            String message;
            Uri merged = null;
            try {
                equal = batch.equalExposure();
                if (!equal) {
                    message = "N7 · 实测曝光不一致";
                } else {
                    if (batch.n7UntrimmedExposure != null) {
                        long actualNs = batch.results[0].get(CaptureResult.SENSOR_EXPOSURE_TIME);
                        int actualIso = batch.results[0].get(CaptureResult.SENSOR_SENSITIVITY);
                        double ratio = batch.n7UntrimmedExposure.ratioTo(actualNs, actualIso);
                        batch.n7PreviewExposureScale = (float) Math.min(Math.pow(2.0, 2.0 / 3.0), Math.max(1.0, ratio));
                    }
                    N7Sharpness.Selection selection = N7Sharpness.select(batch);
                    selectedCount = selection.indices.length;
                    Log.i(tag, "Sharpness: kept=" + Arrays.toString(selection.indices)
                        + " regions=" + selection.regions + " cutoff=" + selection.cutoff
                        + " scores=" + Arrays.toString(selection.scores));
                    merged = N7Job.merge(context, batch, selection.indices,
                            (done, total) -> main.post(() -> listener.n7Progress(done, total)),
                            fallback -> main.post(() -> listener.n7Fallback(fallback))).uri;
                    message = "N7 · 合成 DNG 和 JPEG 已保存";
                }
            } catch (Exception | OutOfMemoryError error) {
                Log.w(tag, "N7 processing", error);
                message = "N7 · 合成失败";
            } finally {
                batch.close();
                Arrays.fill(batch.frames, null);
                burstWriting = false;
            }
            try {
                JSONObject metrics = new JSONObject()
                    .put("frames", batch.received).put("equalExposure", equal)
                    .put("selectedFrames", selectedCount)
                    .put("shutterToRequestMs", (batch.submittedAt - batch.shutterAt) / 1e6)
                    .put("shutterToFirstCaptureCallbackMs", batch.firstStartedAt == 0 ? JSONObject.NULL
                        : (batch.firstStartedAt - batch.shutterAt) / 1e6)
                    .put("firstToLastSensorFrameMs", (batch.timestamps[batch.timestamps.length - 1] - batch.timestamps[0]) / 1e6)
                    .put("shutterToAllRawBuffersMs", (capturedAt - batch.shutterAt) / 1e6)
                    .put("shutterToDngSavedMs", merged == null ? JSONObject.NULL
                        : (SystemClock.elapsedRealtimeNanos() - batch.shutterAt) / 1e6)
                    .put("previewExposureScale", batch.n7PreviewExposureScale);
                JsrSfBurst.N7MeteredExposure meter = batch.n7MeteredExposure;
                if (meter != null) {
                    metrics.put("exposureMetering", meter.mode.name())
                            .put("forcedBaseIso", meter.forcedBaseIso == 0 ? JSONObject.NULL : meter.forcedBaseIso)
                            .put("requestedExposureNs", meter.requested.shutterNs).put("requestedIso", meter.requested.iso)
                            .put("meteredExposureNs", meter.actual.shutterNs).put("meteredIso", meter.actual.iso)
                            .put("burstExposureNs", batch.results[0].get(CaptureResult.SENSOR_EXPOSURE_TIME))
                            .put("burstIso", batch.results[0].get(CaptureResult.SENSOR_SENSITIVITY))
                            .put("rawClippedSamples", meter.stats.clipped).put("rawMeteredSamples", meter.stats.samples)
                            .put("rawMeterWhite", meter.stats.white).put("rawMeterFrames", meter.frames)
                            .put("rawClippingLimit", meter.mode.allowedClipped(meter.stats.samples));
                }
                RawStore.audit(context, "n7-capture.json", metrics);
            } catch (Exception error) { Log.w(tag, "Capture metrics", error); }
            String outcome = message;
            Uri output = merged;
            main.post(() -> listener.n7Finished(outcome, output));
        });
    }

    private CaptureResult physicalResult(TotalCaptureResult result) {
        return lens.id.equals(lens.openId) ? result : result.getPhysicalCameraResults().get(lens.id);
    }

    private static final class HighlightCapture {
        final ExposureMetering mode;
        final ExposureMetering.Search search;
        final long n7ShutterAt;
        final float focusDistance;
        AutoExposure requested, bestRequested, bestActual;
        Image bestImage;
        CaptureResult bestResult;
        RawHighlightMeter.Stats bestStats;

        HighlightCapture(ExposureMetering mode, ExposureMetering.Search search, long n7ShutterAt, float focusDistance) {
            this.mode=mode;
            this.search=search;
            this.n7ShutterAt=n7ShutterAt;
            this.focusDistance=focusDistance;
        }

        void close() {
            if(bestImage!=null)bestImage.close();
            bestImage=null;
        }
    }

    private void beginHighlightCapture(long n7ShutterAt) {
        Range<Long> time=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> gain=lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        long limit=Math.max(lens.autoShutterLimitNs(),lens.maxShutter());
        limit=time.clamp(limit);
        ExposureMetering.Search search=new ExposureMetering.Search(time.getLower(),limit,gain.getLower(),
                forceBaseIso?lens.baseIso():gain.getUpper());
        highlightCapture=new HighlightCapture(meteringMode,search,n7ShutterAt,observedFocus);
        submitSingleFrame(search.start(autoExposure()));
    }

    private boolean finishHighlightFrame(long shutter) throws Exception {
        HighlightCapture capture=highlightCapture;
        Integer actualIso=pendingResult.get(CaptureResult.SENSOR_SENSITIVITY);
        if(actualIso==null||actualIso<=0)throw new java.io.IOException("缺少测光 RAW 的实测 ISO");
        RawHighlightMeter.Stats stats=RawHighlightMeter.measure(pendingImage,lens.characteristics,pendingResult,
                activeStream.maximumResolution,capture.mode);
        boolean allowed=stats.clipped<=capture.mode.allowedClipped(stats.samples);
        if(capture.search.observe(shutter,actualIso,allowed)) {
            capture.bestStats=stats;
            if(capture.n7ShutterAt!=0){
                capture.bestRequested=capture.requested;
                capture.bestActual=new AutoExposure(shutter,actualIso);
                pendingImage.close();
            }else{
                capture.close();
                capture.bestImage=pendingImage;
                capture.bestResult=pendingResult;
            }
        }else pendingImage.close();
        pendingImage=null;
        pendingResult=null;
        AutoExposure next=capture.search.next(stats.rank/(double)stats.white);
        if(next!=null){submitSingleFrame(next);return false;}
        if(capture.bestStats==null) {
            failCapture(capture.mode.label+"：未找到符合高光限制的曝光，"
                    +(capture.n7ShutterAt!=0?"未启动 N7 连拍":"未保存 DNG"));
            return false;
        }
        if(capture.n7ShutterAt!=0){
            JsrSfBurst.N7MeteredExposure metering=new JsrSfBurst.N7MeteredExposure(capture.mode,
                    capture.bestRequested,capture.bestActual,capture.bestStats,capture.search.frames(),
                    forceBaseIso?lens.baseIso():0,capture.focusDistance);
            worker.removeCallbacks(captureTimeout);
            clearPending();
            submitJsrSfBurst(capture.n7ShutterAt,false,false,true,1.0,metering);
            return false;
        }
        // Save the checked buffer itself: a separate recapture could clip after scene movement.
        pendingImage=capture.bestImage;
        pendingResult=capture.bestResult;
        capture.bestImage=null;
        return true;
    }

    private int stillDegrees() {
        Integer angle = lens.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        return Math.floorMod((angle==null?0:angle)+(lens.frontFacing?-deviceDegrees:deviceDegrees),360);
    }
    private int rawOrientation() {
        int rotated=stillDegrees();
        return rotated == 90 ? 6 : rotated == 180 ? 3 : rotated == 270 ? 8 : 1;
    }
    private void captureOne(CaptureStyles.Shot style){
        if(!ready||busy||session==null)return;
        boolean protect=meteringMode!=ExposureMetering.STANDARD;
        if(protect && manual){status("RAW 高光测光需要自动曝光，请先恢复自动",true);return;}
        if(protect && (!lens.manual() || jpegMode || lowGainReader!=null || activeStream.highResolution()
                || !RawHighlightMeter.supports(activeStream.format))){
            status("当前输出不支持 RAW 高光测光，请切换普通 RAW 或系统自动",true);return;
        }
        busy=true;
        captureStyle=style;
        if(protect)beginHighlightCapture(0);
        else submitSingleFrame(manual||!lens.manual()?null:autoExposure());
    }

    private void submitSingleFrame(AutoExposure planned){
        final int token=generation;
        final long shot=++captureSequence;
        if(highlightCapture!=null)highlightCapture.requested=planned;
        String prefix=highlightCapture!=null&&highlightCapture.n7ShutterAt!=0?"N7 · ":"";
        status(highlightCapture==null?"正在采集 RAW":prefix+highlightCapture.mode.label+" · 正在检测 RAW 高光（"
                +(highlightCapture.search.frames()+1)+"/"+ExposureMetering.Search.MAX_FRAMES+"）",false);
        if(highlightCapture==null||highlightCapture.search.frames()==0){
            worker.removeCallbacks(captureTimeout);
            worker.postDelayed(captureTimeout,activeStream.remosaic?40000:20000);
        }
        try{
            CaptureRequest.Builder request=createRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);request.addTarget(reader.getSurface());apply(request);
            if(lowGainReader!=null)request.addTarget(lowGainReader.getSurface());
            if(Build.VERSION.SDK_INT>=31 && activeStream.maximumResolution) {
                request.set(CaptureRequest.SENSOR_PIXEL_MODE,CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
                if (activeStream.previewInMaximumMode) request.addTarget(previewSurface);
            }
            if(jpegMode){setIfAvailable(request,CaptureRequest.JPEG_ORIENTATION,stillDegrees());setIfAvailable(request,CaptureRequest.JPEG_QUALITY,(byte)97);}
            if(lens.manual()){
                long exposureNs=applyStillExposure(request,planned);
                if(highlightCapture!=null&&highlightCapture.n7ShutterAt!=0&&minBurstFrameDuration>0)
                    setIfAvailable(request,CaptureRequest.SENSOR_FRAME_DURATION,Math.max(minBurstFrameDuration,exposureNs));
            }
            if(highlightCapture!=null)applyCaptureFocus(request,highlightCapture.focusDistance);
            if(highlightCapture!=null&&Boolean.TRUE.equals(lens.characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))
                setIfAvailable(request,CaptureRequest.CONTROL_AWB_LOCK,true);
            session.capture(request.build(),new CameraCaptureSession.CaptureCallback(){
                public void onCaptureStarted(CameraCaptureSession s,CaptureRequest r,long timestamp,long frameNumber){if(s==session)latestCaptureTimestamp=Math.max(latestCaptureTimestamp,timestamp);}
                public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest r,TotalCaptureResult result){
                    if(token!=generation||shot!=captureSequence||!busy)return;
                    pendingResult=physicalResult(result);
                    if(pendingResult==null){failCapture("此镜头未返回匹配的物理传感器信息，请切换其他镜头");return;}
                    if(Build.VERSION.SDK_INT>=31 && activeStream.maximumResolution){
                        Integer mode=pendingResult.get(CaptureResult.SENSOR_PIXEL_MODE);
                        if(!Objects.equals(mode,CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)){
                            failCapture("HAL 未返回可写入 DNG 的最大分辨率传感器信息");return;
                        }
                        Boolean grouped=pendingResult.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED);
                        if(activeStream.remosaic&&!Boolean.FALSE.equals(grouped)){
                            remosaicInputResult=result;
                        }else if(Boolean.TRUE.equals(grouped)||Boolean.TRUE.equals(result.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED))){
                            failCapture("此输出仍是传感器分组 CFA，不能保存为标准 Bayer DNG");return;
                        }
                    }
                    tryWrite();
                }
                public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){if(token==generation&&shot==captureSequence&&busy)failCapture("拍摄失败，请重试");}
                public void onCaptureBufferLost(CameraCaptureSession s,CaptureRequest r,Surface target,long frame){
                    if(token==generation&&shot==captureSequence&&busy)failCapture("缺少拍摄 RAW，请重试");
                }
            },worker);
        }catch(Exception e){failCapture("拍摄失败："+e.getMessage());}
    }
    private void submitRemosaic(long timestamp){
        final int token=generation;
        final long shot=captureSequence;
        try{
            CaptureRequest.Builder request=device.createReprocessCaptureRequest(remosaicInputResult);
            request.addTarget(reader.getSurface());
            remosaicTimestamp=timestamp;
            remosaicSubmitted=true;
            remosaicWriter.queueInputImage(pendingImage);
            pendingImage=null;
            pendingResult=null;
            remosaicInputResult=null;
            status("正在硬件重排 RAW",false);
            session.capture(request.build(),new CameraCaptureSession.CaptureCallback(){
                public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest r,TotalCaptureResult result){
                    if(token!=generation||shot!=captureSequence||s!=session||!busy)return;
                    if(!Objects.equals(remosaicTimestamp,result.get(CaptureResult.SENSOR_TIMESTAMP))
                            ||!Objects.equals(result.get(CaptureResult.SENSOR_PIXEL_MODE),CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                            ||Boolean.TRUE.equals(result.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED))){
                        failCapture("硬件重排结果无效，未保存 DNG");return;
                    }
                    pendingResult=result;
                    tryWrite();
                }
                public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){
                    if(token==generation&&shot==captureSequence&&s==session&&busy)failCapture("硬件重排失败");
                }
            },worker);
        }catch(Exception e){failCapture("硬件重排失败："+e.getMessage());}
    }
    private void tryWrite(){
        if(pendingImage==null||pendingResult==null)return;
        Long expected=pendingResult.get(CaptureResult.SENSOR_TIMESTAMP);
        if(expected==null){failCapture("缺少 RAW 时间戳，未保存");return;}
        if(pendingImage.getTimestamp()<expected){pendingImage.close();pendingImage=null;return;}
        if(pendingImage.getTimestamp()!=expected){failCapture("RAW 与拍摄结果不匹配，未保存");return;}
        if(!actualBaseIso(pendingResult)){failCapture(BASE_ISO_MISMATCH);return;}
        if(remosaicInputResult!=null){submitRemosaic(expected);return;}
        DualGainProfile dual=output.profile==null?null:output.profile.dualGain;
        if(dual!=null){
            if(pendingLowGain==null)return;
            if(pendingLowGain.getTimestamp()<expected){pendingLowGain.close();pendingLowGain=null;return;}
            if(pendingLowGain.getTimestamp()!=expected){failCapture("双增益 RAW 时间戳不匹配，未保存");return;}
        }
        Long shutter=pendingResult.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        if(shutter==null||shutter<=0){
            failCapture("缺少有效的实测快门，本帧未保存");return;
        }
        HighlightCapture highlight=highlightCapture;
        try{
            if(highlight!=null&&!finishHighlightFrame(shutter))return;
            worker.removeCallbacks(captureTimeout);status(jpegMode?"正在保存原图":"正在保存原始 DNG",false);
            CaptureStyles.Shot style = captureStyle;
            String instant = CaptureStyles.instantPreset(style.style);
            RawStore.Saved saved;
            if(dual!=null)saved=RawStore.writeDualGain(context,pendingImage,pendingLowGain,lens.characteristics,pendingResult,rawOrientation(),dual);
            else saved=jpegMode?RawStore.writeJpeg(context,pendingImage,pendingResult):RawStore.write(context,pendingImage,lens.characteristics,pendingResult,rawOrientation(),instant==null&&!activeStream.highResolution(),activeStream.highResolution());
            saved.metadata.put("exposureMetering",highlight==null?(manual?"MANUAL":ExposureMetering.STANDARD.name()):highlight.mode.name());
            saved.metadata.put("forcedBaseIso",forceBaseIso?lens.baseIso():JSONObject.NULL);
            if(highlight!=null){
                RawHighlightMeter.Stats stats=highlight.bestStats;
                saved.metadata.put("rawClippedSamples",stats.clipped).put("rawMeteredSamples",stats.samples)
                        .put("rawMeterWhite",stats.white).put("rawMeterFrames",highlight.search.frames());
                saved.metadata.put("rawClippingLimit",highlight.mode.allowedClipped(stats.samples));
            }
            saved.metadata.put("sensorOutput",output.id);
            saved.metadata.put("maximumResolution",activeStream.maximumResolution);
            saved.metadata.put("hardwareRemosaic",remosaicSubmitted);
            if(output.dcg!=null){
                if(output.dcg.lofic)saved.metadata.put("requestedLofic",true);
                else saved.metadata.put("requestedDcgWord",output.dcg.word);
                try{saved.metadata.put("observedHdrTags",VendorDcg.observed(pendingResult));}
                catch(RuntimeException unavailable){android.util.Log.d("JCam","HDR capture metadata unavailable",unavailable);}
            }
            if(instant!=null){captureTuning(pendingResult,saved.metadata);saved.metadata.put("lensEquivalent",lens.equivalent);}
            saved.metadata.put("cameraId",lens.id);saved.metadata.put("openCameraId",lens.openId);
            saved.metadata.put("requestedSensorOutput",output.id);
            saved.metadata.put("requestedSessionOpMode",output.profile==null?0:output.profile.sessionOpMode);
            saved.metadata.put("actualSensorPixelMode",pendingResult.get(CaptureResult.SENSOR_PIXEL_MODE));
            saved.metadata.put("activePhysicalId",pendingResult.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID));
            Integer requestedAwb=pendingResult.getRequest().get(CaptureRequest.CONTROL_AWB_MODE);
            boolean requested5000K=instant!=null&&Objects.equals(requestedAwb,CaptureRequest.CONTROL_AWB_MODE_OFF);
            saved.metadata.put("actualAwbMode",pendingResult.get(CaptureResult.CONTROL_AWB_MODE)).put("actualWbGains",String.valueOf(pendingResult.get(CaptureResult.COLOR_CORRECTION_GAINS))).put("requested5000K",requested5000K).put("deviceDegrees",deviceDegrees).put("exposureNs",pendingResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)).put("iso",pendingResult.get(CaptureResult.SENSOR_SENSITIVITY));android.util.Log.i("JCamCapture","SAVED "+saved.metadata.toString());RawStore.audit(context,"last-capture.json",saved.metadata);
            boolean rawSaved = !jpegMode;
            android.util.Rational evStep = lens.characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            double jpegAutoEv = manual || highlight!=null ? Double.NaN : evStep == null || !evStep.isFinite() ? 0.0 : ev * evStep.doubleValue();
            main.post(()->{
                if (rawSaved) developSingle(saved, style, instant, jpegAutoEv);
                listener.saved(saved);
            });
            clearPending();status(highlight!=null?highlight.mode.label+" · 已保存原始 DNG":rawSaved?"已保存原始 DNG":"原图已保存",ready);update();
        }catch(Exception e){failCapture("保存失败："+e.getMessage());}
    }

    private void developSingle(RawStore.Saved saved, CaptureStyles.Shot style, String instant, double autoEv) {
        if (instant != null) {
            try {
                InstantService.enqueueCapture(context, saved.uri, instant, saved.metadata);
                return;
            } catch (Exception failure) {
                Log.w("JCamCapture", "一瞬未启动，使用单帧显影", failure);
                listener.singleJpegFinished(failure.getMessage());
            }
        }
        if (style.style == CaptureStyles.JTL) {
            DevelopQueue.captured(context, saved.uri, saved.name, "jtl", style.jtlProfile);
        }
        RawRenderPipeline.exportCaptureJpeg(context, saved, style.jpegRecipe(), autoEv, new RenderPipeline.Callback() {
            @Override public void complete(Uri result) { listener.singleJpegFinished(null); }
            @Override public void unavailable(String reason) { listener.singleJpegFinished(reason); }
        });
    }
    @SuppressWarnings({"rawtypes","unchecked"}) private static void captureTuning(CaptureResult result,org.json.JSONObject out){
        try{for(CaptureResult.Key<?> key:result.getKeys()){
            String n=key.getName();String field=(n.equals("org.quic.camera2.statsconfigs.AECLuxIndex")||n.equals("com.xiaomi.mivi2.luxIndex"))?"sceneLux":(n.equals("org.quic.camera2.statsconfigs.AWBFrameControlCCT")||n.equals("xiaomi.miawb.outputdata.cct"))?"sceneCct":null;
            if(field==null||out.has(field))continue;Object v=result.get((CaptureResult.Key)key);double number=v instanceof Number?((Number)v).doubleValue():v instanceof float[]&&((float[])v).length>0?((float[])v)[0]:v instanceof int[]&&((int[])v).length>0?((int[])v)[0]:0;
            if(Double.isFinite(number)&&number>0&&(field.equals("sceneLux")?number<1000:number>=1500&&number<=20000))out.put(field,number);
        }}catch(Exception ignored){}
    }
    private void failCapture(String message){
        discardJsrSfBurst();
        failN7Capture(message);
        clearVivoHdrMetering();
        if (vivoHdrBurst != null) {
            VivoHdrBurst batch = vivoHdrBurst;
            vivoHdrBurst = null;
            try { session.abortCaptures(); } catch (CameraAccessException | RuntimeException ignored) {}
            burstWriting = true;
            burstWriter.execute(() -> {
                try {
                    RawStore.Saved saved = VivoHdrProcessor.recover(context, batch);
                    if (saved != null) main.post(() -> listener.burstSaved(saved.uri));
                } catch (Exception error) {
                    Log.w("JCamVivoHdr", "Incomplete HDR recovery", error);
                } finally {
                    batch.close();
                    burstWriting = false;
                }
            });
        }
        boolean resetRemosaic=remosaicSubmitted;
        worker.removeCallbacks(captureTimeout);clearPending();
        if(resetRemosaic&&activeTexture!=null){
            // An input may remain queued after a failed reprocess request. Recreate the session.
            SurfaceTexture texture=activeTexture;
            Lens current=lens;
            openWorker(current,texture);
            status(message+"，正在重新连接相机",false);
            return;
        }
        status(message,ready);update();
    }

    private void discardJsrSfBurst() {
        JsrSfBurst batch = sfBurst;
        if (batch == null) return;
        sfBurst = null;
        if (session != null) {
            try { session.abortCaptures(); } catch (CameraAccessException | RuntimeException ignored) {}
        }
        batch.close();
    }

    private void clearPending(){
        if(highlightCapture!=null){highlightCapture.close();highlightCapture=null;}
        if(pendingImage!=null)pendingImage.close();if(pendingLowGain!=null)pendingLowGain.close();
        pendingImage=null;pendingLowGain=null;pendingResult=null;remosaicInputResult=null;
        remosaicTimestamp=null;remosaicSubmitted=false;captureStyle=null;busy=false;
    }
    void close(){worker.post(this::closeWorker);}
    private void clearVivoHdrMetering() {
        if (vivoHdrMetering != null) vivoHdrMetering.closeImage();
        vivoHdrMetering = null;
    }
    private void closeWorker(){
        cancelOpenWait();
        discardJsrSfBurst();
        failN7Capture("N7 拍摄已中止");
        clearVivoHdrMetering();
        vivoHdrCalibration = null;
        if (vivoHdrBurst != null) {
            vivoHdrBurst.close();
            vivoHdrBurst = null;
        }
        vivoHdrAvailable = false;
        n7Available = false;
        nightAvailable = false;
        generation++;activeTexture=null;ready=false;jsrSfAvailable=false;sfBurst=null;publishingBurst=false;latestCaptureTimestamp=0;
        clearFocus();shotAfterFocus=null;focusCrop=null;
        if (n7MeterTimeout != null) worker.removeCallbacks(n7MeterTimeout);
        n7MeterTimeout = null;
        pendingJsrSfShutterAt=0;minBurstFrameDuration=0;worker.removeCallbacks(jsrSfMeteringTimeout);
        worker.removeCallbacks(captureTimeout);clearPending();repeating=null;repeatingUsedInstant5000K=false;
        if(session!=null){session.close();session=null;}if(device!=null){device.close();device=null;}releaseStreams();
    }
    private void releaseStreams(){
        activeStream=null;
        if(remosaicWriter!=null){remosaicWriter.close();remosaicWriter=null;}
        if(reader!=null){reader.close();reader=null;}
        if(lowGainReader!=null){lowGainReader.close();lowGainReader=null;}
        if(previewSurface!=null){previewSurface.release();previewSurface=null;}
    }
    void destroy(){worker.post(()->{closeWorker();previewMeter.shutdown();burstWriter.shutdown();thread.quitSafely();});}
}
