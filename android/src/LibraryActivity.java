package io.github.spinor001.xiugou;

import android.app.*;
import android.content.*;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.json.*;

/** Completed downloads only. All actions are scoped to recorded content URIs. */
public final class LibraryActivity extends Activity {
    private static final int BLUE=0xff285bea,INK=0xff162440,GREY=0xff526783,RED=0xffae301b;
    private static final int TRASH=154;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final Rows rows=new Rows();
    private List<LibraryIndex.Item> all=Collections.emptyList(),shown=Collections.emptyList();
    private Map<String,Integer> duplicates;
    private String focus,trash;
    private EditText query;
    private Spinner category,order;
    private TextView summary,note;
    private Button clear,cancel;
    private boolean busy;
    private volatile boolean cancelled;

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private GradientDrawable background(int color){
        GradientDrawable bg=new GradientDrawable();bg.setColor(color);bg.setCornerRadius(dp(14));return bg;
    }
    private TextView text(String label,int size,int color){
        TextView t=new TextView(this);t.setText(label);t.setTextSize(size);t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);return t;
    }
    private Button button(String label,boolean main,View.OnClickListener click){
        Button b=new Button(this);b.setText(label);b.setTextSize(14);b.setAllCaps(false);
        b.setMinimumWidth(0);b.setMinWidth(0);b.setMinHeight(0);
        b.setPadding(dp(6),0,dp(6),0);
        b.setTextColor(main?0xffffffff:BLUE);b.setBackground(background(main?BLUE:0xffe7eeff));
        b.setOnClickListener(v->{if(!busy||b==cancel)click.onClick(v);else toast("请等待当前操作完成");});
        return b;
    }
    private LinearLayout line(){
        LinearLayout v=new LinearLayout(this);v.setGravity(Gravity.CENTER_VERTICAL);return v;
    }
    private LinearLayout column(){
        LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);return v;
    }
    private void fill(LinearLayout parent,View v,int height){
        parent.addView(v,new LinearLayout.LayoutParams(0,height,1));
    }
    private Spinner picker(String[] labels){
        Spinner spinner=new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,labels));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onItemSelected(AdapterView<?> v,View row,int position,long id){filter();}
            public void onNothingSelected(AdapterView<?> v){}
        });
        return spinner;
    }
    private void toast(String what){Toast.makeText(this,what,Toast.LENGTH_SHORT).show();}
    private String size(long bytes){
        return bytes<0?"大小未知":android.text.format.Formatter.formatShortFileSize(this,bytes);
    }

    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        getWindow().setStatusBarColor(BLUE);
        focus=saved==null?getIntent().getStringExtra("focus"):saved.getString("focus");
        if(saved!=null)trash=saved.getString("trash");
        LinearLayout root=column();root.setBackgroundColor(0xfff4f6fb);
        root.setPadding(dp(16),dp(14),dp(16),0);
        LinearLayout title=line();
        title.addView(button("返回",false,v->finish()),dp(56),dp(44));
        TextView heading=text("下载文件",21,INK);heading.setPadding(dp(14),0,0,0);
        fill(title,heading,-2);
        title.addView(button("查重复",true,v->findDuplicates()),dp(82),dp(44));
        root.addView(title);
        query=new EditText(this);query.setHint("搜索文件名或相对路径");query.setSingleLine();
        query.setTextColor(INK);query.setTextSize(16);query.setPadding(dp(14),0,dp(12),0);
        query.setBackground(background(0xffffffff));
        LinearLayout.LayoutParams input=new LinearLayout.LayoutParams(-1,dp(48));input.topMargin=dp(13);
        root.addView(query,input);
        LinearLayout filters=line();
        category=picker(LibraryIndex.TYPES);order=picker(LibraryIndex.ORDER);
        fill(filters,category,dp(48));fill(filters,order,dp(48));root.addView(filters);
        LinearLayout totals=line();summary=text("",14,GREY);fill(totals,summary,-2);
        clear=button("查看全部",false,v->reset());
        totals.addView(clear,dp(86),dp(38));
        cancel=button("停止",false,v->{cancelled=true;note.setText("正在停止…");});
        cancel.setVisibility(View.GONE);totals.addView(cancel,dp(62),dp(38));
        root.addView(totals);
        note=text("",14,BLUE);note.setPadding(0,dp(4),0,dp(6));root.addView(note);
        ListView list=new ListView(this);list.setDivider(null);list.setAdapter(rows);list.setSelector(android.R.color.transparent);
        list.setOnItemClickListener((v,row,n,id)->{if(!busy)more(rows.getItem(n));});
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1));setContentView(root);
        if(saved!=null){
            query.setText(saved.getString("query",""));
            category.setSelection(saved.getInt("category",0));order.setSelection(saved.getInt("order",0));
        }
        query.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable text){filter();}
        });
    }
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        out.putString("focus",focus);out.putString("trash",trash);out.putString("query",query.getText().toString());
        out.putInt("category",category.getSelectedItemPosition());out.putInt("order",order.getSelectedItemPosition());
    }
    @Override protected void onResume(){super.onResume();reload();}
    @Override protected void onDestroy(){cancelled=true;worker.shutdown();super.onDestroy();}

    private void reload(){
        all=LibraryIndex.read(DownloadService.history(this));
        filter();
    }
    private void reset(){
        focus=null;duplicates=null;query.setText("");category.setSelection(0);order.setSelection(0);
        note.setText("");filter();
    }
    private void filter(){
        if(summary==null)return;
        String search=query.getText().toString();
        int type=category.getSelectedItemPosition();
        shown=LibraryIndex.filter(all,search,type,order.getSelectedItemPosition(),focus,duplicates);
        long bytes=0;boolean known=true;
        for(LibraryIndex.Item item:shown){if(item.bytes<0)known=false;else bytes+=item.bytes;}
        String info=shown.isEmpty()?(all.isEmpty()?"暂无已下载文件":"未找到匹配文件"):
            (duplicates!=null?"重复文件 · ":"")+shown.size()+" 项"+(known?"  ·  "+size(bytes):"");
        summary.setText(info);clear.setVisibility(focus==null&&duplicates==null&&search.isEmpty()&&type<=0?View.GONE:View.VISIBLE);
        rows.notifyDataSetChanged();
    }

    private final class Rows extends BaseAdapter {
        public int getCount(){return shown.size();}
        public LibraryIndex.Item getItem(int position){return shown.get(position);}
        public long getItemId(int n){return n;}
        public View getView(int n,View convert,ViewGroup parent){
            Card card=convert==null?new Card():(Card)convert.getTag();
            card.bind(getItem(n));return card.frame;
        }
    }

    private final class Card {
        LibraryIndex.Item current;
        final LinearLayout frame=column();
        final TextView name=text("",16,INK),path=text("",13,GREY),info=text("",13,GREY);
        final Button view=button("打开",true,v->open(current,false));
        final Button send=button("分享",false,v->share(current));
        final Space gap=new Space(LibraryActivity.this);
        Card(){
            frame.setTag(this);frame.setPadding(0,dp(1),0,dp(10));
            LinearLayout card=column();card.setBackground(background(0xffffffff));card.setPadding(dp(14),dp(12),dp(14),dp(12));
            name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.MIDDLE);card.addView(name);
            path.setSingleLine();path.setEllipsize(TextUtils.TruncateAt.MIDDLE);card.addView(path);
            info.setPadding(0,dp(5),0,dp(10));card.addView(info);
            LinearLayout actions=line();
            fill(actions,view,dp(42));
            actions.addView(new Space(LibraryActivity.this),dp(8),1);
            fill(actions,send,dp(42));
            actions.addView(gap,dp(8),1);
            fill(actions,button("更多",false,v->more(current)),dp(42));
            card.addView(actions);frame.addView(card);
        }
        void bind(LibraryIndex.Item item){
            current=item;
            name.setText(item.name);
            path.setVisibility(item.name.equals(item.path)?View.GONE:View.VISIBLE);
            path.setText(item.path);
            view.setText(playable(item)?"播放":DownloadName.extension(item.name).equals("apk")?"打开目录":"打开");
            send.setVisibility(item.legacy!=null?View.GONE:View.VISIBLE);
            gap.setVisibility(send.getVisibility());
            String detail=item.legacy!=null?"旧版任务 · 请在系统下载列表查看":
                    LibraryIndex.TYPES[item.category]+"  ·  "+size(item.bytes)+(item.tree.isEmpty()?"":"  ·  自选目录");
            if(item.completed>0)detail+="  ·  "+android.text.format.DateFormat.format("yyyy-MM-dd HH:mm",item.completed);
            if(duplicates!=null)detail="重复组 "+duplicates.get(item.uri)+"  ·  "+detail;
            info.setText(detail);
        }
    }
    private boolean playable(LibraryIndex.Item item){return item.legacy==null&&PlayerActivity.supports(item.name);}
    private void launch(Intent intent){
        try{startActivity(intent);}
        catch(ActivityNotFoundException e){report("未找到支持该文件的应用");}
        catch(RuntimeException e){report("无法打开，请检查文件和保存目录的访问权限");}
    }
    private void open(LibraryIndex.Item item,boolean external){
        if(item.legacy!=null){launch(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));return;}
        Uri uri=Uri.parse(item.uri);
        if(!external&&playable(item)){
            if(item.track>=0&&item.tracks!=null){
                launch(PlayerActivity.playlist(this,item.tracks,item.track));
            }else launch(new Intent(this,PlayerActivity.class).setData(uri).putExtra("name",item.name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            return;
        }
        if("apk".equals(DownloadName.extension(item.name))){
            try{
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(ApkFiles.folder(item.tree),
                        DocumentsContract.Document.MIME_TYPE_DIR));
            }catch(RuntimeException ignored){launch(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));}
            return;
        }
        launch(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,TaskOutput.mime(item.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
    private void share(LibraryIndex.Item item){
        Uri uri=Uri.parse(item.uri);
        Intent send=new Intent(Intent.ACTION_SEND).setType(TaskOutput.mime(item.name))
                .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(item.name,uri));
        launch(Intent.createChooser(send,"分享文件"));
    }

    private void more(LibraryIndex.Item item){
        List<String> options=new ArrayList<>();
        if(playable(item))options.add("使用其他应用打开");
        if(item.uri.startsWith("content://media/")&&DownloadName.mayLackSuffix(item.name))
            options.add("检查 APK 后缀");
        if(item.legacy==null)Collections.addAll(options,"重命名","SHA-256 校验");
        options.add("仅移除记录");
        if(item.legacy==null)options.add("删除文件");
        new AlertDialog.Builder(this).setTitle(item.path).setItems(options.toArray(new String[0]),(d,k)->{
            switch(options.get(k)){
                case "使用其他应用打开":open(item,true);break;
                case "检查 APK 后缀":checkApk(item);break;
                case "重命名":inspect(item,this::rename);break;
                case "SHA-256 校验":verify(item);break;
                case "仅移除记录":new AlertDialog.Builder(this).setTitle("仅移除记录？")
                        .setMessage(item.name+"\n原文件会保留在保存目录。").setNegativeButton("取消",null)
                        .setPositiveButton("移除记录",(dialog,w)->removeRecord(item.uri,item.legacy)).show();break;
                case "删除文件":inspect(item,this::confirmDelete);break;
            }
        }).setNegativeButton("返回",null).show();
    }

    private void report(String text){note.setTextColor(RED);note.setText(text);}
    private void progress(String text){note.setTextColor(BLUE);note.setText(text);}
    private String reason(Exception e){
        if(e instanceof SecurityException)return "保存目录授权已失效，请重新授权后再试";
        if(e instanceof FileNotFoundException)return "文件已移走或权限已失效";
        if(e instanceof IOException&&e.getMessage()!=null)return e.getMessage();
        return "无法处理该文件，请检查文件和目录权限";
    }
    private <T>void work(String label,boolean canCancel,Callable<T> job,Consumer<T> done){
        if(busy)return;
        busy=true;cancelled=false;progress(label);cancel.setVisibility(canCancel?View.VISIBLE:View.GONE);
        worker.execute(()->{
            T result=null;Exception error=null;
            try{result=job.call();}catch(Exception e){error=e;}
            T value=result;Exception failure=error;
            ui.post(()->{
                busy=false;
                if(isDestroyed()||isFinishing())return;
                cancel.setVisibility(View.GONE);
                if(canCancel&&cancelled)progress("已停止");
                else if(failure!=null)report(reason(failure));
                else{progress("");done.accept(value);}
            });
        });
    }
    private void inspect(LibraryIndex.Item item,Consumer<LibraryFiles> ready){
        work("读取文件信息…",false,()->new LibraryFiles(getContentResolver(),item.uri),ready);
    }
    private void removeRecord(String uri,String legacy){
        try{
            DownloadService.saveHistory(this,LibraryIndex.without(DownloadService.history(this),uri,legacy));
            if(!isDestroyed()){
                focus=null;duplicates=null;reload();progress("已移除记录");
            }
        }catch(JSONException e){if(!isDestroyed())report("更新历史记录失败");}
    }
    private void checkApk(LibraryIndex.Item item){
        work("检查安装包…",false,()->new ApkFiles.Review(this,Uri.parse(item.uri)),review->{
            if(review.pkg==null){report("未识别为 APK，原文件未改动");return;}
            review.confirm(this,()->work("正在改名…",false,()->{
                String actual=review.rename(getContentResolver());
                ui.post(()->DownloadService.renamed(getApplicationContext(),review.uri,actual));
                return actual;
            },name->{duplicates=null;reload();progress("已改名为 "+name);}));
        });
    }
    private void rename(LibraryFiles file){
        EditText input=new EditText(this);input.setSingleLine();input.setText(file.name);
        int end=file.name.lastIndexOf('.');
        input.setSelection(0,end<=0?file.name.length():end);
        AlertDialog edit=new AlertDialog.Builder(this).setTitle("重命名").setMessage("请保留原扩展名，同名文件不会被覆盖。")
                .setView(input).setNegativeButton("取消",null).setPositiveButton("保存",null).show();
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String next;
            try{next=LibraryIndex.rename(file.name,input.getText().toString());}
            catch(IOException e){input.setError(e.getMessage());return;}
            edit.dismiss();
            work("正在重命名…",false,()->{
                Uri uri=file.rename(next);
                String actual=ApkFiles.displayName(getContentResolver(),uri,next);
                ui.post(()->{
                    DownloadService.renamed(getApplicationContext(),file.uri,uri,actual);
                    PlaybackQueue.renamed(getApplicationContext(),file.uri.toString(),uri.toString());
                    if(file.uri.toString().equals(focus))focus=uri.toString();
                    duplicates=null;
                });
                return actual;
            },name->{reload();progress("已重命名为 "+name);});
        });
    }
    private void confirmDelete(LibraryFiles file){
        boolean recoverable=Build.VERSION.SDK_INT>=30&&!file.document;
        new AlertDialog.Builder(this).setTitle(recoverable?"移入系统回收站？":"删除文件？")
            .setMessage(file.name+"  ·  "+size(file.size)+"\n删除文件也会移除下载记录。")
            .setNegativeButton("取消",null).setPositiveButton("继续",(d,w)->{
                if(recoverable){
                    try{
                        PendingIntent intent=MediaStore.createTrashRequest(getContentResolver(),
                                Collections.singletonList(file.uri),true);
                        trash=file.uri.toString();
                        startIntentSenderForResult(intent.getIntentSender(),TRASH,null,0,0,0);
                        return;
                    }catch(IntentSender.SendIntentException|RuntimeException ignored){trash=null;}
                }
                new AlertDialog.Builder(this).setTitle("确认永久删除？")
                    .setMessage("该文件无法移入系统回收站。此操作无法撤销。\n"+file.name)
                    .setNegativeButton("取消",null).setPositiveButton("永久删除",(dialog,which)->
                        work("正在删除…",false,()->{
                            file.delete();
                            ui.post(()->removeRecord(file.uri.toString(),null));
                            return file.name;
                        },name->progress("已删除 "+name))).show();
            }).show();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=TRASH||trash==null)return;
        if(result==RESULT_OK){removeRecord(trash,null);progress("已移入系统回收站");}
        else progress("已取消，保留原文件和记录");
        trash=null;
    }

    private void check()throws InterruptedIOException{
        if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedIOException("已停止");
    }
    private long lastProgress;
    private void step(String text,long bytes)throws InterruptedIOException{
        check();
        long now=SystemClock.elapsedRealtime();
        if(now-lastProgress<220)return;
        lastProgress=now;
        ui.post(()->{if(!isDestroyed()&&!cancelled&&busy)progress(bytes<=0?text:text+"  ·  "+size(bytes));});
    }
    private void verify(LibraryIndex.Item item){
        work("正在计算 SHA-256…",true,()->{
            LibraryFiles file=new LibraryFiles(getContentResolver(),item.uri);
            return file.digest(bytes->step("正在校验 SHA-256",bytes));
        },digest->{
            LinearLayout panel=column();panel.setPadding(dp(20),dp(8),dp(20),dp(4));
            TextView hash=text(digest,14,INK);hash.setTypeface(Typeface.MONOSPACE);hash.setTextIsSelectable(true);
            panel.addView(hash);
            EditText expected=new EditText(this);expected.setHint("粘贴预期的 SHA-256");expected.setSingleLine();
            expected.setText(item.expected);panel.addView(expected);
            TextView result=text("",15,GREY);panel.addView(result);
            Runnable compare=()->{
                String wanted=expected.getText().toString().trim();
                boolean valid=wanted.matches("(?i)[0-9a-f]{64}");
                boolean equal=digest.equalsIgnoreCase(wanted);
                result.setText(wanted.isEmpty()?"可输入 64 位十六进制值进行对照":!valid?"校验值应为 64 位十六进制":
                        equal?"SHA-256 一致":"SHA-256 不一致，请检查文件来源");
                result.setTextColor(wanted.isEmpty()?GREY:equal?BLUE:RED);
            };
            expected.addTextChangedListener(new TextWatcher(){
                public void beforeTextChanged(CharSequence s,int a,int b,int c){}
                public void onTextChanged(CharSequence s,int a,int b,int c){}
                public void afterTextChanged(Editable s){compare.run();}
            });
            compare.run();
            panel.addView(button("复制 SHA-256",false,v->{
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("SHA-256",digest));
                toast("已复制");
            }));
            new AlertDialog.Builder(this).setTitle(item.name).setView(panel).setPositiveButton("完成",null).show();
        });
    }
    private void findDuplicates(){
        List<LibraryIndex.Item> files=all;
        work("按实际大小分组…",true,()->{
            Set<String> seen=new HashSet<>();
            List<LibraryFiles> readable=new ArrayList<>();
            int current=0,skipped=0;
            for(LibraryIndex.Item item:files){
                step("读取大小  "+(++current)+" / "+files.size(),0);
                if(item.legacy!=null||!seen.add(item.uri))continue;
                try{readable.add(new LibraryFiles(getContentResolver(),item.uri));}
                catch(IOException|RuntimeException e){skipped++;}
            }
            LibraryIndex.Matches matches=LibraryIndex.duplicates(readable,
                    (stage,total,bytes)->step("对照 SHA-256  "+stage+" / "+total,bytes));
            matches.skipped+=skipped;
            return matches;
        },matches->{
            reset();
            if(matches.count>0)duplicates=matches.groups;
            filter();
            String text=matches.count==0?"未找到重复内容":"共 "+matches.count+" 组相同文件，未自动删除";
            progress(text+(matches.skipped>0?" · "+matches.skipped+" 项不可读取或大小未知":""));
        });
    }
}
