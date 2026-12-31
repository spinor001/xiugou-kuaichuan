package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.videolan.libvlc.*;
import org.videolan.libvlc.interfaces.*;

/** The only inputs are a local, granted content URI or an active task and file number. */
public final class PlayerActivity extends Activity {
    static boolean supports(String name){return BtStream.Entry.mediaType(name)!=null;}
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final List<File> subtitles=new ArrayList<>();
    private LibVLC lib;
    private MediaPlayer player;
    private BtStream.Lease lease;
    private ParcelFileDescriptor descriptor;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private FrameLayout canvas;
    private LinearLayout top,tools,audioPanel;
    private TextureView video;
    private TextView label,status,elapsed,duration,second,audioTitle,audioInfo;
    private Button picture;
    private String mediaName;
    private int displayedAudio=-1;
    private CaptionTrack captions;
    private int secondaryDelay,secondarySize=18;
    private Button toggle,speed;
    private SeekBar seek;
    private String task;
    private boolean dragging,ended,failed,visible,ready,pausedByFocus;
    private volatile boolean destroyed;
    private long length,replayAt=-1;
    private int brightness,contrast,saturation,effect;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String value,int size){
        TextView view=new TextView(this);view.setText(value);view.setTextSize(size);
        view.setTextColor(Color.WHITE);view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }
    private LinearLayout line(){
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);return row;
    }
    private Button button(String name,View.OnClickListener action){
        Button b=new Button(this);b.setAllCaps(false);b.setText(name);b.setTextSize(14);
        b.setMinWidth(0);b.setMinimumWidth(0);b.setPadding(dp(4),0,dp(4),0);
        b.setBackgroundResource(android.R.drawable.list_selector_background);b.setTextColor(Color.WHITE);
        b.setOnClickListener(v->{showControls();action.onClick(v);});return b;
    }
    private void equal(LinearLayout row,View view){row.addView(view,new LinearLayout.LayoutParams(0,dp(46),1));}
    private void addOverlay(View view,int where){
        canvas.addView(view,new FrameLayout.LayoutParams(-1,-2,where));
    }
    private void message(String s){Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    private void status(String s){
        status.setText(s);status.setVisibility(s.isEmpty()?View.GONE:View.VISIBLE);
    }
    private void screen(boolean keep){
        if(keep)getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        audio=getSystemService(AudioManager.class);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener(change->{
                if(player==null)return;
                if(change<0&&player.isPlaying()){
                    pausedByFocus=change!=AudioManager.AUDIOFOCUS_LOSS;
                    player.pause();
                }else if(change==AudioManager.AUDIOFOCUS_GAIN&&pausedByFocus&&visible){
                    pausedByFocus=false;player.play();
                }
            }).build();
        task=getIntent().getStringExtra("task");
        buildViews();
        status(task==null?"正在打开媒体":"正在等待已校验的 BT 分块…");
        worker.execute(()->{
            BtStream.Lease live=null;
            ParcelFileDescriptor local=null;
            try{
                Uri uri=getIntent().getData();
                String name=getIntent().getStringExtra("name");
                if(task!=null)live=BtStream.open(task,getIntent().getIntExtra("index",-1));
                else if(uri!=null&&"content".equals(uri.getScheme())){
                    local=getContentResolver().openFileDescriptor(uri,"r");
                    if(local==null)throw new FileNotFoundException();
                    name=displayName(uri,name);
                }else throw new FileNotFoundException();
                final BtStream.Lease stream=live;
                final ParcelFileDescriptor fd=local;
                final String title=name;
                ui.post(()->{
                    if(destroyed){close(stream);close(fd);return;}
                    lease=stream;descriptor=fd;mediaName=title;label.setText(title);startPlayer();
                });
            }catch(IOException|RuntimeException e){
                close(live);close(local);
                ui.post(()->fail(task==null?"无法读取文件，请检查文件是否仍存在":"任务已结束或暂停，请从任务列表重新打开"));
            }
        });
    }
    private String displayName(Uri uri,String fallback){
        try(Cursor c=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(c!=null&&c.moveToFirst()&&!c.isNull(0))return c.getString(0);
        }catch(RuntimeException ignored){}
        return fallback;
    }
    private void buildViews(){
        canvas=new FrameLayout(this);canvas.setBackgroundColor(Color.BLACK);
        video=new TextureView(this);canvas.addView(video,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
        video.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->resize());
        video.setOnClickListener(v->{if(tools.isShown())hideControls();else showControls();});
        buildAudioPanel();
        second=text("",secondarySize);second.setGravity(Gravity.CENTER);
        second.setShadowLayer(dp(3),0,dp(1),Color.BLACK);
        second.setMaxLines(3);second.setEllipsize(TextUtils.TruncateAt.END);
        second.setVisibility(View.GONE);second.setBackgroundColor(0x99000000);
        second.setPadding(dp(8),dp(3),dp(8),dp(3));
        canvas.addView(second,new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL));
        status=text("",15);status.setGravity(Gravity.CENTER);status.setPadding(dp(20),dp(10),dp(20),dp(10));
        status.setBackgroundColor(0xa0121b2b);addOverlay(status,Gravity.CENTER);
        top=line();top.setPadding(dp(8),dp(5),dp(8),dp(5));top.setBackgroundColor(0xb5121b2b);
        top.addView(button("返回",v->finish()),dp(54),dp(46));
        label=text(getIntent().getStringExtra("name"),16);
        label.setSingleLine();label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        top.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        top.addView(button("旋转",v->setRequestedOrientation(
            getResources().getConfiguration().orientation==Configuration.ORIENTATION_PORTRAIT?
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT)),dp(54),dp(46));
        addOverlay(top,Gravity.TOP);
        tools=new LinearLayout(this);tools.setOrientation(LinearLayout.VERTICAL);
        tools.setBackgroundColor(0xd6121b2b);tools.setPadding(dp(14),dp(8),dp(14),dp(8));
        LinearLayout progress=line();
        elapsed=text("00:00",13);duration=text("--:--",13);progress.addView(elapsed);
        seek=new SeekBar(this);seek.setMax(10000);seek.setEnabled(false);
        seek.setContentDescription("播放进度");progress.addView(seek,new LinearLayout.LayoutParams(0,dp(42),1));
        progress.addView(duration);tools.addView(progress);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int n,boolean user){
                if(user)elapsed.setText(time(length*n/10000));
                if(user&&!dragging)jump(length*n/10000);
            }
            public void onStartTrackingTouch(SeekBar bar){dragging=true;ui.removeCallbacks(hide);}
            public void onStopTrackingTouch(SeekBar bar){dragging=false;jump(length*bar.getProgress()/10000);showControls();}
        });
        LinearLayout controls=line();
        equal(controls,button("−10 秒",v->{if(player!=null)jump(player.getTime()-10000);}));
        toggle=button("暂停",v->toggle());toggle.setTextColor(0xff96bdff);equal(controls,toggle);
        equal(controls,button("+10 秒",v->{if(player!=null)jump(player.getTime()+10000);}));
        speed=button("1×",v->speedMenu());equal(controls,speed);
        tools.addView(controls);
        LinearLayout menus=line();
        equal(menus,button("字幕",v->subtitleMenu()));
        equal(menus,button("声音",v->audioMenu()));
        picture=button("画面",v->pictureMenu());equal(menus,picture);
        tools.addView(menus);addOverlay(tools,Gravity.BOTTOM);
        setContentView(canvas);
    }
    private void buildAudioPanel(){
        audioPanel=column();audioPanel.setGravity(Gravity.CENTER);
        audioPanel.setVisibility(View.GONE);
        audioPanel.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0xff1e3357,0xff101b30,0xff09101e}));
        audioPanel.setPadding(dp(22),dp(66),dp(22),dp(160));
        View cover=new View(this){
            final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
            final Drawable icon=getApplicationInfo().loadIcon(getPackageManager());
            @Override protected void onDraw(Canvas c){
                float r=Math.min(dp(92),Math.min(getHeight()/2f,getWidth()/2f));
                if(r<dp(12))return;
                c.translate(getWidth()/2f,getHeight()/2f);
                ink.setStyle(Paint.Style.FILL);ink.setColor(0xff0b1426);c.drawCircle(0,0,r,ink);
                ink.setStyle(Paint.Style.STROKE);ink.setStrokeWidth(dp(1));ink.setColor(0xff263854);
                for(int i=6;i<=13;i++)c.drawCircle(0,0,r*i/14,ink);
                int size=Math.round(.36f*r);
                Path circle=new Path();circle.addCircle(0,0,size,Path.Direction.CW);c.clipPath(circle);
                icon.setBounds(-size,-size,size,size);icon.draw(c);
            }
        };
        audioPanel.addView(cover,new LinearLayout.LayoutParams(-1,0,1));
        audioTitle=text("",20);audioTitle.setSingleLine();audioTitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        audioTitle.setGravity(Gravity.CENTER);audioPanel.addView(audioTitle,-1,-2);
        audioInfo=text("",14);audioInfo.setGravity(Gravity.CENTER);audioInfo.setTextColor(0xffadcbff);
        audioInfo.setPadding(0,dp(6),0,0);audioPanel.addView(audioInfo,-1,-2);
        audioPanel.addView(new Space(this),new LinearLayout.LayoutParams(-1,0,.32f));
        canvas.addView(audioPanel,new FrameLayout.LayoutParams(-1,-1));
    }
    private void updateAudioPanel(){
        boolean only=player.getVideoTracksCount()==0&&player.getAudioTracksCount()>0;
        if(only!=(audioPanel.getVisibility()==View.VISIBLE)){
            audioPanel.setVisibility(only?View.VISIBLE:View.GONE);
            picture.setVisibility(only?View.GONE:View.VISIBLE);
            label.setText(only?"音频播放":mediaName);
            audioTitle.setText(mediaName);
            displayedAudio=-1;showControls();
        }
        if(!only)return;
        int id=player.getAudioTrack();
        if(id==displayedAudio)return;
        IMedia media=player.getMedia();
        if(media==null)return;
        try{
            for(int i=0;i<media.getTrackCount();i++){
                IMedia.Track track=media.getTrack(i);
                if(!(track instanceof IMedia.AudioTrack)||track.id!=id)continue;
                IMedia.AudioTrack a=(IMedia.AudioTrack)track;
                List<String> details=new ArrayList<>();
                if(a.codec!=null&&!a.codec.trim().isEmpty()){
                    String codec=a.codec.split(" \\(",2)[0].trim();
                    details.add(codec.length()<=8?codec.toUpperCase(Locale.ROOT):codec);
                }
                if(a.rate>0)details.add((a.rate%1000==0?Integer.toString(a.rate/1000):Float.toString(a.rate/1000f))+" kHz");
                if(a.channels>0)details.add(a.channels==1?"单声道":a.channels==2?"立体声":a.channels+" 声道");
                audioInfo.setText(TextUtils.join("  ·  ",details));
                displayedAudio=id;break;
            }
        }finally{media.release();}
    }
    private void startPlayer(){
        try{
            ArrayList<String> options=new ArrayList<>(Arrays.asList("--no-video-title-show","--no-sub-autodetect-file",
                "--no-metadata-network-access","--network-caching=1200","--no-stats"));
            lib=new LibVLC(this,options);
            player=new MediaPlayer(lib);
            IVLCVout vout=player.getVLCVout();
            vout.setVideoView(video);vout.attachViews();resize();
            player.setEventListener(this::event);
            Media media=lease==null?new Media(lib,descriptor.getFileDescriptor()):new Media(lib,Uri.parse(lease.url));
            try{
                media.setHWDecoderEnabled(true,false);
                if(lease!=null)media.addOption(":network-caching=1200");
                player.setMedia(media);
            }finally{media.release();}
            if(visible)play();
            ui.post(tick);
        }catch(RuntimeException|LinkageError e){
            fail("无法启动内置播放器，请检查设备与文件格式");
        }
    }
    private void resize(){
        if(player!=null&&video.getWidth()>0&&video.getHeight()>0)
            player.getVLCVout().setWindowSize(video.getWidth(),video.getHeight());
        positionCaption();
    }
    private void positionCaption(){
        if(player==null||captions==null)return;
        int margin=dp(62);
        IMedia.VideoTrack track=player.getCurrentVideoTrack();
        if(track!=null&&track.width>0&&track.height>0){
            int pictureHeight=(int)(video.getWidth()*(double)track.height/track.width);
            margin=Math.max(margin,(video.getHeight()-pictureHeight)/2+dp(6));
        }
        FrameLayout.LayoutParams where=(FrameLayout.LayoutParams)second.getLayoutParams();
        where.setMargins(dp(10),margin,dp(10),0);second.setLayoutParams(where);
    }
    private void updateCaption(){
        String next=captions==null||ended||failed?"":captions.at(player.getTime()-secondaryDelay);
        if(!next.contentEquals(second.getText()))second.setText(next);
        second.setVisibility(next.isEmpty()?View.GONE:View.VISIBLE);
    }
    private void play(){
        if(player==null||failed)return;
        if(audio.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED){
            if(ended){
                player.stop();
                // VLC duplicates a content FD. The duplicate shares its cursor
                // with our descriptor, so a new decoder would start at EOF.
                if(descriptor!=null){
                    try{Os.lseek(descriptor.getFileDescriptor(),0,OsConstants.SEEK_SET);}
                    catch(ErrnoException e){
                        // A provider can return a pipe. Open a fresh grant-backed
                        // stream off the UI thread via the normal startup path.
                        recreate();return;
                    }
                }
                ended=false;ready=false;seek.setProgress(0);elapsed.setText("00:00");status("");
            }
            player.play();showControls();
        }else{toggle.setText("播放");status("系统音频正被使用，请稍后点播放");}
    }
    private void toggle(){
        if(player==null)return;
        pausedByFocus=false;
        if(player.isPlaying())player.pause();else play();
    }
    private void jump(long target){
        if(ended&&length>0){
            replayAt=Math.max(0,Math.min(length-1,target));
            play();return;
        }
        if(player==null||length<=0||!player.isSeekable()){message("当前媒体暂不可拖动");return;}
        long to=Math.max(0,Math.min(length-1,target));
        if(lease!=null)status("优先下载 "+time(to)+" 附近的分块…");
        player.setTime(to,false);second.setVisibility(View.GONE);
    }
    private void fail(String reason){
        if(destroyed)return;
        failed=true;second.setVisibility(View.GONE);screen(false);status(reason);showControls();toggle.setText("返回");
        toggle.setOnClickListener(v->finish());
    }
    private void event(MediaPlayer.Event e){
        if(destroyed||failed)return;
        switch(e.type){
            case MediaPlayer.Event.Playing:
                ready=true;ended=false;positionCaption();toggle.setText("暂停");status("");screen(true);showControls();
                if(replayAt>=0){long to=replayAt;replayAt=-1;jump(to);}
                if(!visible)player.pause();
                break;
            case MediaPlayer.Event.Buffering:
                if(!ended&&e.getBuffering()<100)
                    status((lease!=null?"正在缓冲 BT 分块  ":"缓冲中  ")+(int)e.getBuffering()+"%");
                else if(!ended)status("");
                break;
            case MediaPlayer.Event.Paused:
                toggle.setText("播放");screen(false);showControls();break;
            case MediaPlayer.Event.EndReached:
                ended=true;second.setVisibility(View.GONE);seek.setProgress(10000);elapsed.setText(time(length));toggle.setText("重播");screen(false);showControls();
                status(audioPanel.isShown()?"":"播放结束");audio.abandonAudioFocusRequest(focus);break;
            case MediaPlayer.Event.EncounteredError:
                fail(task==null?"无法解码此媒体，请检查格式或文件完整性":"分块暂不可用，请确认任务和在线节点后重试");break;
        }
    }
    static String time(long ms){
        long n=Math.max(0,ms/1000);
        return n<3600?String.format(Locale.ROOT,"%02d:%02d",n/60,n%60):
            String.format(Locale.ROOT,"%d:%02d:%02d",n/3600,n/60%60,n%60);
    }
    private final Runnable tick=new Runnable(){
        public void run(){
            if(player==null||destroyed||failed)return;
            if(lease!=null&&lease.isClosed()){fail("BT 任务已暂停或停止");return;}
            if(ready&&!ended){
                length=Math.max(0,player.getLength());
                duration.setText(length>0?time(length):"--:--");
                seek.setEnabled(length>0&&player.isSeekable());
                if(!dragging){
                    long pos=Math.max(0,player.getTime());
                    elapsed.setText(time(pos));seek.setProgress(length>0?(int)(pos*10000/length):0);
                }
                updateAudioPanel();
            }
            if(captions!=null)updateCaption();
            ui.postDelayed(this,captions!=null&&visible&&player.isPlaying()?120:400);
        }
    };
    private final Runnable hide=()->{if(player!=null&&player.isPlaying()&&!dragging)hideControls();};
    private void showControls(){
        ui.removeCallbacks(hide);top.setVisibility(View.VISIBLE);tools.setVisibility(View.VISIBLE);
        if(!failed&&!dragging)ui.postDelayed(hide,4300);
    }
    private void hideControls(){
        if(failed||audioPanel.getVisibility()==View.VISIBLE)return;
        top.setVisibility(View.GONE);tools.setVisibility(View.GONE);
    }
    private void speedMenu(){
        if(player==null)return;
        float[] values={.5f,.75f,1f,1.25f,1.5f,1.75f,2f,3f,4f};
        String[] labels={"0.5×","0.75×","1×","1.25×","1.5×","1.75×","2×","3×","4×"};
        int selected=-1;
        for(int i=0;i<values.length;i++)if(Math.abs(values[i]-player.getRate())<.01)selected=i;
        new AlertDialog.Builder(this).setTitle("播放速度").setSingleChoiceItems(labels,selected,(d,i)->{
            player.setRate(values[i]);speed.setText(labels[i]);d.dismiss();
        }).show();
    }
    private void tracks(boolean sub){
        MediaPlayer.TrackDescription[] tracks=sub?player.getSpuTracks():player.getAudioTracks();
        if(tracks==null||tracks.length==0){message(sub?"没有字幕轨道，可加载本地字幕":"未发现音轨");return;}
        String[] labels=new String[tracks.length];
        int current=sub?player.getSpuTrack():player.getAudioTrack(),selected=-1;
        for(int i=0;i<tracks.length;i++){
            labels[i]=tracks[i].id<0?"关闭":tracks[i].name;
            if(tracks[i].id==current)selected=i;
        }
        new AlertDialog.Builder(this).setTitle(sub?"字幕轨道":"音轨").setSingleChoiceItems(labels,selected,(d,i)->{
            boolean ok=sub?player.setSpuTrack(tracks[i].id):player.setAudioTrack(tracks[i].id);
            if(!ok)message("切换失败，请重试");d.dismiss();
        }).show();
    }
    private interface Adjust { void set(int value); }
    private SeekBar adjust(LinearLayout panel,String what,String suffix,int min,int max,int initial,Adjust change){
        TextView caption=text(what+"  "+initial+suffix,15);
        caption.setPadding(dp(16),dp(10),dp(12),0);
        panel.addView(caption);
        SeekBar bar=new SeekBar(this);
        bar.setMax(max-min);bar.setProgress(initial-min);bar.setContentDescription(what);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar view,int n,boolean user){
                caption.setText(what+"  "+(min+n)+suffix);change.set(min+n);
            }
            public void onStartTrackingTouch(SeekBar v){}
            public void onStopTrackingTouch(SeekBar v){}
        });
        panel.addView(bar,new LinearLayout.LayoutParams(-1,dp(46)));
        return bar;
    }
    private void timing(LinearLayout panel,String title,int value,Adjust fn){
        SeekBar bar=adjust(panel,title," ms",-5000,5000,value,fn);
        LinearLayout row=line();
        equal(row,button("−100 ms",v->bar.incrementProgressBy(-100)));
        equal(row,button("重置",v->bar.setProgress(5000)));
        equal(row,button("+100 ms",v->bar.incrementProgressBy(100)));
        panel.addView(row);
    }
    private void panel(String title,LinearLayout column){
        ScrollView scroll=new ScrollView(this);scroll.addView(column);
        new AlertDialog.Builder(this).setTitle(title).setView(scroll).setPositiveButton("完成",null).show();
    }
    private LinearLayout column(){
        LinearLayout box=new LinearLayout(this);box.setOrientation(LinearLayout.VERTICAL);return box;
    }
    private void subtitleMenu(){
        if(player==null)return;
        LinearLayout box=column(),items=line();
        equal(items,button("选择轨道",v->tracks(true)));
        equal(items,button("加载字幕",v->pickSubtitle(1)));
        equal(items,button("关闭主字幕",v->player.setSpuTrack(-1)));box.addView(items);
        timing(box,"主字幕延迟",delay(player.getSpuDelay()),n->player.setSpuDelay(1000L*n));
        LinearLayout extra=line();
        equal(extra,button("叠加第二字幕",v->pickSubtitle(2)));
        equal(extra,button("移除第二字幕",v->{captions=null;updateCaption();}));
        box.addView(extra);
        adjust(box,"第二字幕字号"," sp",12,34,secondarySize,n->{secondarySize=n;second.setTextSize(n);});
        timing(box,"第二字幕延迟",secondaryDelay,n->{secondaryDelay=n;updateCaption();});
        panel("字幕",box);
    }
    private void pickSubtitle(int code){
        Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        if(code==2)message("请选择 SRT 或 WebVTT 文本字幕");
        try{startActivityForResult(pick,code);}catch(ActivityNotFoundException e){message("未找到文件选择器");}
    }
    private static int delay(long micros){return (int)Math.max(-5000,Math.min(5000,micros/1000));}
    private void readSecond(Uri uri){
        try(InputStream in=getContentResolver().openInputStream(uri)){
            if(in==null)throw new FileNotFoundException();
            CaptionTrack decoded=CaptionTrack.read(in);
            ui.post(()->{
                if(destroyed||player==null)return;
                captions=decoded;positionCaption();updateCaption();message("已叠加第二字幕");
            });
        }catch(IOException|RuntimeException e){
            ui.post(()->{if(!destroyed)message("请检查第二字幕是否为 UTF-8 / UTF-16 的 SRT 或 WebVTT，最大 4 MiB");});
        }
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if((code!=1&&code!=2)||result!=RESULT_OK||data==null||data.getData()==null||!"content".equals(data.getData().getScheme()))return;
        Uri uri=data.getData();
        if(code==2){worker.execute(()->readSecond(uri));return;}
        worker.execute(()->{
            File tmp=null;
            try{
                String name=displayName(uri,"subtitle.srt");
                if(!name.matches("(?i).+\\.(srt|ass|ssa|vtt|sub|smi|sami|ttml)"))
                    throw new IOException("请选择 SRT、ASS、VTT 等字幕文件");
                tmp=File.createTempFile("subtitle-",name.substring(name.lastIndexOf('.')),getCacheDir());
                try(InputStream in=getContentResolver().openInputStream(uri);FileOutputStream out=new FileOutputStream(tmp)){
                    if(in==null)throw new FileNotFoundException();
                    int n,total=0;byte[] bytes=new byte[16384];
                    while((n=in.read(bytes))>=0){
                        if(destroyed||(total+=n)>16*1024*1024)throw new IOException("字幕文件过大");
                        out.write(bytes,0,n);
                    }
                    if(total==0)throw new IOException("字幕文件为空");
                }
                File file=tmp;
                ui.post(()->{
                    if(destroyed||player==null){file.delete();return;}
                    if(player.addSlave(IMedia.Slave.Type.Subtitle,file.getPath(),true)){
                        subtitles.add(file);message("已加载 "+name);
                    }else{file.delete();message("无法载入字幕");}
                });
            }catch(IOException|RuntimeException e){
                if(tmp!=null)tmp.delete();
                ui.post(()->{if(!destroyed)message("请检查字幕格式、大小与读取权限");});
            }
        });
    }
    private void audioMenu(){
        if(player==null)return;
        LinearLayout box=column(),buttons=line();
        equal(buttons,button("选择音轨",v->tracks(false)));
        equal(buttons,button("音效",v->effects()));box.addView(buttons);
        adjust(box,"播放音量","%",0,100,Math.max(0,Math.min(100,player.getVolume())),n->player.setVolume(n));
        timing(box,"声音延迟",delay(player.getAudioDelay()),n->player.setAudioDelay(1000L*n));
        panel("声音",box);
    }
    private void effects(){
        String[] labels={"原声","人声增强","低音增强","夜间柔和"};
        new AlertDialog.Builder(this).setTitle("均衡器").setSingleChoiceItems(labels,effect,(d,k)->{
            MediaPlayer.Equalizer eq=k==0?null:MediaPlayer.Equalizer.create();
            if(eq!=null){
                eq.setPreAmp(k==2?-4:-2);
                for(int i=0;i<MediaPlayer.Equalizer.getBandCount();i++){
                    float hz=MediaPlayer.Equalizer.getBandFrequency(i);
                    eq.setAmp(i,k==1?(hz<250?-4:hz<4500?3:0):k==2?(hz<250?5:0):(hz<300||hz>6000?-6:0));
                }
            }
            if(player.setEqualizer(eq))effect=k;else message("当前音频输出不支持均衡器");d.dismiss();
        }).show();
    }
    private void pictureMenu(){
        if(player==null)return;
        LinearLayout box=column(),buttons=line();
        equal(buttons,button("画面比例",v->{
            String[] labels={"自动","16:9","4:3","2.35:1","1:1"};
            String[] values={null,"16:9","4:3","235:100","1:1"};
            new AlertDialog.Builder(this).setTitle("画面比例").setItems(labels,(d,i)->player.setAspectRatio(values[i])).show();
        }));
        box.addView(buttons);
        SeekBar light=adjust(box,"亮度","",-80,80,brightness,n->{brightness=n;applyPicture();});
        SeekBar gain=adjust(box,"对比度","",-80,80,contrast,n->{contrast=n;applyPicture();});
        SeekBar color=adjust(box,"饱和度","",-100,100,saturation,n->{saturation=n;applyPicture();});
        equal(buttons,button("还原画面",v->{
            light.setProgress(80);gain.setProgress(80);color.setProgress(100);player.setAspectRatio(null);
        }));
        LinearLayout presets=line();
        equal(presets,button("暗部提亮",v->{light.setProgress(106);gain.setProgress(74);color.setProgress(100);}));
        equal(presets,button("鲜明",v->{light.setProgress(80);gain.setProgress(92);color.setProgress(120);}));
        equal(presets,button("黑白",v->{light.setProgress(80);gain.setProgress(80);color.setProgress(0);}));
        box.addView(presets);
        panel("画面",box);
    }
    private void applyPicture(){
        float gain=1+contrast/100f,offset=brightness+128*(1-gain);
        ColorMatrix color=new ColorMatrix();color.setSaturation(1+saturation/100f);
        color.postConcat(new ColorMatrix(new float[]{
            gain,0,0,0,offset, 0,gain,0,0,offset, 0,0,gain,0,offset, 0,0,0,1,0}));
        Paint paint=new Paint();paint.setColorFilter(new ColorMatrixColorFilter(color));
        video.setLayerPaint(paint);
    }
    @Override protected void onResume(){
        super.onResume();visible=true;
        if(player!=null&&!ready&&!failed)play();
    }
    @Override protected void onStop(){
        visible=false;pausedByFocus=false;
        if(player!=null&&player.isPlaying())player.pause();
        audio.abandonAudioFocusRequest(focus);screen(false);super.onStop();
    }
    private static void close(Closeable c){if(c!=null)try{c.close();}catch(IOException ignored){}}
    @Override protected void onDestroy(){
        destroyed=true;ui.removeCallbacks(tick);ui.removeCallbacks(hide);
        if(player!=null){
            player.setEventListener(null);
            player.getVLCVout().detachViews();
        }
        // A BT read can block until a piece arrives. Unblock it before native stop,
        // and never wait on the UI thread for a network read or decoder teardown.
        worker.execute(()->{
            close(lease);
            if(player!=null){player.stop();player.release();}
            close(descriptor);
            if(lib!=null)lib.release();
            for(File f:subtitles)f.delete();
        });
        worker.shutdown();super.onDestroy();
    }
}
