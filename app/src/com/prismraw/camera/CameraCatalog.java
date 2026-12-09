package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Size;
import android.util.SizeF;
import java.util.*;
import org.json.*;

/** Camera2 routes and bounded stream combinations for Bayer capture. */
final class CameraCatalog {
    static final class Stream {
        final int format;
        final Size raw, preview;
        final boolean maximumResolution, previewInMaximumMode, preferredPreview, remosaic;
        Stream(int format, Size raw, Size preview, boolean maximumResolution, boolean previewInMaximumMode,
               boolean preferredPreview, boolean remosaic) {
            this.remosaic = remosaic;
            this.format = format;
            this.raw = raw;
            this.preview = preview;
            this.maximumResolution = maximumResolution;
            this.previewInMaximumMode = previewInMaximumMode;
            this.preferredPreview = preferredPreview;
        }
        boolean highResolution() { return maximumResolution || pixels(raw) > 32_000_000; }
        String outputId() { return highResolution() ? "raw:" + raw : Output.DEFAULT.id; }
        String exactId() { return "stream:" + format + ":" + raw + ":" + maximumResolution; }
    }

    static final class Output {
        static final Output DEFAULT = new Output("default", "默认 RAW", null);
        final String id, label, rawId;
        final VendorDcg dcg;
        final CameraProfile profile;

        Output(String id, String label, VendorDcg dcg) {
            this(id, label, dcg, null);
        }

        Output(String id, String label, VendorDcg dcg, CameraProfile profile) {
            this.id = dcg == null ? id : dcg.id() + "/" + id;
            this.rawId = id;
            this.label = label;
            this.dcg = dcg;
            this.profile = profile;
        }
    }

    static List<Output> outputs(CameraEngine.Lens lens) {
        Map<String, Output> choices = new LinkedHashMap<>();
        for (CameraEngine.Lens route = lens; route != null; route = route.alternative) {
            Set<String> seen = new HashSet<>();
            for (Stream stream : route.streams) {
                if (!seen.add(stream.exactId())) continue;
                String rawId = stream.outputId();
                String size = stream.highResolution()
                        ? String.format(Locale.US, " · %.1f MP · %s", pixels(stream.raw) / 1e6, stream.raw) : "";
                choices.computeIfAbsent(rawId, key -> stream.highResolution()
                        ? new Output(key, "高像素 RAW" + size, null) : Output.DEFAULT);
                String exactLabel = String.format(Locale.US, "%s · %s · %.1f MP%s",
                        stream.format == ImageFormat.RAW_SENSOR ? "RAW_SENSOR" :
                            stream.format == ImageFormat.RAW12 ? "RAW12" : "RAW10",
                        stream.raw, pixels(stream.raw) / 1e6, stream.maximumResolution ? " · 最大读出" : "");
                choices.computeIfAbsent(stream.exactId(), key -> new Output(key, exactLabel, null));
                if (stream.format != ImageFormat.RAW_SENSOR) continue;
                for (VendorDcg dcg : route.dcgModes) {
                    String label = dcg.lofic ? "LOFIC · 单 RAW 会话请求" : "DCG HDR · " + dcg.bits() + " 位请求";
                    Output hdr = new Output(rawId, label + size, dcg);
                    choices.putIfAbsent(hdr.id, hdr);
                }
            }
        }
        List<Output> outputs = new ArrayList<>();
        if (choices.remove(Output.DEFAULT.id) != null) outputs.add(Output.DEFAULT);
        outputs.addAll(choices.values());
        return outputs;
    }

    static boolean supports(CameraEngine.Lens route, Stream stream, Output output) {
        if (stream.remosaic && (output.profile != null || output.dcg != null)) return false;
        if (output.profile != null) return output.profile.supports(route, stream);
        if (!stream.preferredPreview) return false;
        return (stream.outputId().equals(output.rawId) || stream.exactId().equals(output.rawId)) && (output.dcg == null
                || (stream.format == ImageFormat.RAW_SENSOR
                    && route.dcgModes.stream().anyMatch(mode -> mode.id().equals(output.dcg.id()))));
    }

    static boolean supportsN7(CameraEngine.Lens lens, Stream stream, Output output) {
        return lens.manual() && output.dcg == null && output.profile == null && !stream.highResolution()
                && JsrSfBurst.supportsN7(stream.format, stream.raw.getWidth(), stream.raw.getHeight());
    }

    static boolean supportsN7Output(CameraEngine.Lens lens, Output output) {
        for (CameraEngine.Lens route = lens; route != null; route = route.alternative) {
            for (Stream stream : route.streams)
                if (supports(route, stream, output) && supportsN7(route, stream, output)) return true;
        }
        return false;
    }

    static boolean supportsDefaultVivoBurst(CameraEngine.Lens lens) {
        for (CameraEngine.Lens route = lens; route != null; route = route.alternative) {
            for (Stream stream : route.streams)
                if (supports(route, stream, Output.DEFAULT) && supportsVivoBurst(route, stream)) return true;
        }
        return false;
    }

    static boolean supportsVivoBurst(CameraEngine.Lens lens, Stream stream) {
        return lens.manual() && !stream.highResolution() && VivoHdrBurst.supports(lens.characteristics,
                stream.format, stream.raw.getWidth(), stream.raw.getHeight());
    }

    static boolean supportsNight(CameraEngine.Lens lens, Stream stream) {
        return !lens.frontFacing && stream.raw.getWidth() <= 8192 && stream.raw.getHeight() <= 8192
                && supportsVivoBurst(lens, stream);
    }

    static boolean supportsDefaultNight(CameraEngine.Lens lens) {
        for (CameraEngine.Lens route = lens; route != null; route = route.alternative) {
            for (Stream stream : route.streams) {
                if (supports(route, stream, Output.DEFAULT) && supportsNight(route, stream)) return true;
            }
        }
        return false;
    }

    private static long pixels(Size s){return (long)s.getWidth()*s.getHeight();}
    private static long rank(Size s,Size array,Rect active){
        long n=pixels(s);
        boolean sensor=s.equals(array)||(active!=null&&s.getWidth()==active.width()&&s.getHeight()==active.height());
        long score=ColorDng.supports(s.getWidth(),s.getHeight())?100000000L+n:n<=16000000L?50000000L+n:-n;
        return sensor?score+300000000L:score;
    }
    static List<Size> rawChoices(Size[] normal,Size[] high,Size array,Rect active,int format){
        Set<Size> unique=new LinkedHashSet<>();
        for(Size[] group:new Size[][]{normal,high})if(group!=null)for(Size s:group){
            if(!validRawSize(s,format)||pixels(s)>32_000_000)continue;
            unique.add(s);
        }
        List<Size> ranked=new ArrayList<>(unique);
        ranked.sort(Comparator.comparingLong((Size s)->rank(s,array,active)).reversed());
        // Prefer the calibrated sensor geometry. Keep regular-stream and smaller fallbacks.
        LinkedHashSet<Size> choices=new LinkedHashSet<>();
        if(!ranked.isEmpty()){
            choices.add(ranked.get(0));
            if(normal!=null)for(Size s:ranked)if(Arrays.asList(normal).contains(s)){choices.add(s);break;}
            choices.add(Collections.min(ranked,Comparator.comparingLong(CameraCatalog::pixels)));
            choices.addAll(ranked);
        }
        return new ArrayList<>(choices);
    }

    private static boolean validRawSize(Size size, int format) {
        return size != null && size.getWidth() >= 32 && size.getHeight() >= 32
                && pixels(size) <= Integer.MAX_VALUE / 2
                && (format == ImageFormat.RAW_SENSOR
                    || (size.getWidth() % 4 == 0 && size.getHeight() % 2 == 0));
    }

    private static void addStreams(List<Stream> streams, StreamConfigurationMap map, Size[] previews,
                                   CameraCharacteristics sensor, int format, boolean maxMode, boolean direct) {
        Size[] normal = sizes(map, format, false), slow = sizes(map, format, true);
        Set<Size> selected = new LinkedHashSet<>();
        if (!maxMode) {
            selected.addAll(rawChoices(normal, slow,
                    sensor.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                    sensor.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE), format));
        }
        Set<Size> high = new TreeSet<>(Comparator.comparingLong(CameraCatalog::pixels).reversed()
                .thenComparingInt(Size::getWidth));
        for (Size[] group : new Size[][]{normal, slow}) {
            if (group == null) continue;
            for (Size size : group) {
                if (validRawSize(size, format) && (maxMode || pixels(size) > 32_000_000)) high.add(size);
            }
        }
        selected.addAll(high);
        Size[] maximumPreviews = maxMode && format == ImageFormat.RAW_SENSOR
                && map.isOutputSupportedFor(SurfaceTexture.class) ? map.getOutputSizes(SurfaceTexture.class) : null;
        Set<Size> sharedPreviews = maximumPreviews == null ? Collections.emptySet()
                : new HashSet<>(Arrays.asList(maximumPreviews));
        Size[] shared = Arrays.stream(previews).filter(sharedPreviews::contains).toArray(Size[]::new);
        boolean remosaic = maxMode && direct && format == ImageFormat.RAW_SENSOR
                && has(sensor.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING);
        Size[] remosaicInputs = remosaic ? map.getInputSizes(ImageFormat.RAW_SENSOR) : null;
        if (remosaicInputs != null && !has(map.getValidOutputFormatsForInput(ImageFormat.RAW_SENSOR), ImageFormat.RAW_SENSOR))
            remosaicInputs = null;
        for (Size raw : selected) {
            // With a shared non-RAW target, Android can provide remosaiced Bayer at full resolution.
            addPreviewStreams(streams,format,raw,shared,true,true,false);
            if (remosaicInputs != null && Arrays.asList(remosaicInputs).contains(raw))
                addPreviewStreams(streams,format,raw,previews,true,false,true);
            addPreviewStreams(streams,format,raw,previews,maxMode,false,false);
        }
    }
    private static void addPreviewStreams(List<Stream> streams,int format,Size raw,Size[] offered,
                                          boolean maximum,boolean shared,boolean remosaic) {
        List<Size> preferred=previewChoices(offered,raw);
        for(Size size:preferred)streams.add(new Stream(format,raw,size,maximum,shared,true,remosaic));
        for(Size size:offered)if(size!=null&&size.getWidth()>0&&size.getHeight()>0&&!preferred.contains(size))
            streams.add(new Stream(format,raw,size,maximum,shared,false,remosaic));
    }
    static List<Size> previewChoices(Size[] offered,Size raw){
        LinkedHashSet<Size> choices=new LinkedHashSet<>();
        double aspect=(double)raw.getWidth()/raw.getHeight();
        for(int target:new int[]{1920,1440,960,640}){
            double best=Double.MAX_VALUE;Size chosen=null;
            for(Size s:offered){
                if(s==null||s.getWidth()<1||s.getHeight()<1)continue;
                if(target!=1440 && s.getWidth()>target)continue;
                double score=Math.abs(Math.log(((double)s.getWidth()/s.getHeight())/aspect))*5
                    +Math.abs(Math.log((double)s.getWidth()/target));
                if(s.getWidth()>1920||s.getHeight()>1440)score+=10;
                if(score<best){best=score;chosen=s;}
            }
            if(chosen!=null)choices.add(chosen);
        }
        return new ArrayList<>(choices);
    }
    private static Size[] sizes(StreamConfigurationMap map,int format,boolean high){
        try{return high?map.getHighResolutionOutputSizes(format):map.getOutputSizes(format);}
        catch(RuntimeException unavailable){return null;}
    }
    static float equivalent(CameraCharacteristics c,float focal){
        SizeF size=c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        return size==null||size.getWidth()<=0||size.getHeight()<=0||focal<=0?0:
                (float)(43.2666*focal/Math.hypot(size.getWidth(),size.getHeight()));
    }
    static boolean has(int[] values,int value){if(values!=null)for(int v:values)if(v==value)return true;return false;}
    private static CameraCharacteristics queryMetadata(CameraManager manager,String id,boolean expected){
        try{return manager.getCameraCharacteristics(id);}
        catch(IllegalArgumentException|SecurityException e){
            if(expected)android.util.Log.w("JCam","Camera2 metadata inaccessible: "+id,e);
        }catch(CameraAccessException e){
            android.util.Log.w("JCam","Camera2 metadata unavailable: "+id,e);
        }
        return null;
    }

    private static void add(CameraTopology.Route route,CameraCharacteristics c,CameraCharacteristics owner,
                            Map<String,CameraEngine.Lens> lenses,JSONArray record){
        String id=route.id,parent=route.owner;
        try{
            Integer facing=c.get(CameraCharacteristics.LENS_FACING);
            if(facing==null&&!id.equals(parent))facing=owner.get(CameraCharacteristics.LENS_FACING);
            if(facing==null||(facing!=CameraCharacteristics.LENS_FACING_BACK&&facing!=CameraCharacteristics.LENS_FACING_FRONT))return;
            Integer cfa=c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            if(cfa==null||cfa<0||cfa>3)return;
            StreamConfigurationMap map=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if(map==null)return;
            Size[] previews=map.getOutputSizes(SurfaceTexture.class);
            if((previews==null||previews.length==0)&&!id.equals(parent)){
                StreamConfigurationMap ownerMap=owner.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if(ownerMap!=null)previews=ownerMap.getOutputSizes(SurfaceTexture.class);
            }
            if(previews==null||previews.length==0)return;
            StreamConfigurationMap maximum = Build.VERSION.SDK_INT >= 31
                    && owner.getAvailableCaptureRequestKeys().contains(CaptureRequest.SENSOR_PIXEL_MODE)
                    ? c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) : null;
            List<Stream> streams=new ArrayList<>();
            boolean dynamicWhite=c.getAvailableCaptureResultKeys().contains(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
            for (int format : new int[]{ImageFormat.RAW_SENSOR, ImageFormat.RAW12, ImageFormat.RAW10}) {
                Integer white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
                if (format != ImageFormat.RAW_SENSOR
                        && ((white == null || white <= 0 || white >= (format == ImageFormat.RAW10 ? 1024 : 4096)) && !dynamicWhite
                            || c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) == null
                            || c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) == null
                            || c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) == null)) continue;
                addStreams(streams, map, previews, c, format, false, id.equals(parent));
                if (maximum != null) addStreams(streams, maximum, previews, c, format, true, id.equals(parent));
            }
            if(streams.isEmpty())return;
            if(Build.MODEL.toUpperCase(Locale.ROOT).contains("SM-S938")&&"5".equals(id)){
                streams.sort(Comparator.comparingInt(s->s.format==ImageFormat.RAW_SENSOR
                        &&s.raw.getWidth()==4080&&s.raw.getHeight()==3060?0:1));
            }
            float[] f=c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            CameraEngine.Lens lens=new CameraEngine.Lens(id,parent,c,owner,streams,f==null||f.length==0?0:f[0],
                    facing,route.listedOwner);
            CameraEngine.Lens previous=lenses.get(id);
            if(previous==null)lenses.put(id,lens);
            else {
                while(!previous.openId.equals(parent)&&previous.alternative!=null)previous=previous.alternative;
                if(previous.openId.equals(parent))return;
                previous.alternative=lens;
            }
            Stream first=streams.get(0);
            JSONArray streamOptions = new JSONArray();
            Set<String> seen = new LinkedHashSet<>();
            for (Stream stream : streams) {
                String key = stream.format + "/" + stream.raw + "/" + stream.maximumResolution;
                if (seen.add(key)) streamOptions.put(new JSONObject().put("format", stream.format)
                        .put("size", stream.raw.toString()).put("maximumResolution", stream.maximumResolution));
            }
            JSONArray dcgWords = new JSONArray();
            JSONArray reportedDcgWords = new JSONArray();
            for(int word:VendorDcg.reportedModes(c))reportedDcgWords.put(word);
            boolean lofic=false;
            for (VendorDcg dcg : lens.dcgModes) {
                if(dcg.lofic)lofic=true;
                else dcgWords.put(dcg.word);
            }
            record.put(new JSONObject().put("id",id).put("openId",parent).put("route",id.equals(parent)?"direct":"physical")
                .put("listedOwner",route.listedOwner)
                .put("size",first.raw.toString()).put("format",first.format).put("combinations",streams.size())
                .put("rawStreams",streamOptions)
                .put("hardwareRemosaic",streams.stream().anyMatch(stream -> stream.remosaic)).put("dcgWords",dcgWords).put("reportedDcgWords",reportedDcgWords)
                .put("loficSessionRequest",lofic)
                .put("physicalCameraIds",new JSONArray(c.getPhysicalCameraIds()))
                .put("physicalRequestKeys",new JSONArray(lens.physicalRequestKeys))
                .put("vendorRequestKeys",new JSONArray(CameraProfile.vendorNames(owner,false)))
                .put("vendorSessionKeys",new JSONArray(CameraProfile.vendorNames(owner,true)))
                .put("facing",facing).put("cfa",cfa).put("equivalentMm",lens.equivalent).put("manual",lens.manual()));
        }catch(RuntimeException|JSONException e){
            android.util.Log.w("JCam","Camera2 metadata unavailable: "+parent+" / "+id,e);
        }
    }
    static ArrayList<CameraEngine.Lens> discover(CameraManager manager,String[] ids,JSONArray record){
        Set<String> listed=new LinkedHashSet<>(Arrays.asList(ids));
        Map<String,CameraCharacteristics> metadata=new HashMap<>();
        Map<String,Set<String>> physicalByCamera=new LinkedHashMap<>();
        for(String id:listed) readTopology(manager,id,true,metadata,physicalByCamera);
        // Camera2 documents numeric built-in IDs, but some vendor stacks omit usable IDs.
        // Metadata only: never open speculative IDs at startup, and never stop at a gap.
        for(int i=0;i<CameraTopology.BUILT_IN_PROBE_LIMIT;i++){
            String id=Integer.toString(i);
            if(!listed.contains(id))readTopology(manager,id,false,metadata,physicalByCamera);
        }
        Map<String,CameraEngine.Lens> lenses=new LinkedHashMap<>();
        for(CameraTopology.Route route:CameraTopology.routes(listed,physicalByCamera)){
            if(!metadata.containsKey(route.id))metadata.put(route.id,queryMetadata(manager,route.id,true));
            CameraCharacteristics sensor=metadata.get(route.id),owner=metadata.get(route.owner);
            if(sensor!=null&&owner!=null)add(route,sensor,owner,lenses,record);
        }
        ArrayList<CameraEngine.Lens> out=new ArrayList<>(lenses.values());
        out.sort(Comparator.comparingInt((CameraEngine.Lens l)->l.frontFacing?1:0)
                .thenComparingDouble(l->l.equivalent>0?l.equivalent:1000+l.focal));
        return out;
    }

    private static void readTopology(CameraManager manager,String id,boolean listed,
                                     Map<String,CameraCharacteristics> metadata,Map<String,Set<String>> physicalByCamera){
        CameraCharacteristics c=queryMetadata(manager,id,listed);
        metadata.put(id,c);
        if(c==null)return;
        Set<String> physical=has(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
                ?new TreeSet<>(c.getPhysicalCameraIds()):Collections.emptySet();
        physicalByCamera.put(id,physical);
    }

    static int main(List<CameraEngine.Lens> lenses){
        int best=-1;
        for(int i=0;i<lenses.size();i++){
            CameraEngine.Lens lens=lenses.get(i);
            if(lens.frontFacing)continue;
            if(best<0||CameraTopology.preferMain(lens.listedOwner,lens.equivalent,
                    lenses.get(best).listedOwner,lenses.get(best).equivalent))best=i;
        }
        return Math.max(best,0);
    }
}
