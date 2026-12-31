package io.github.spinor001.xiugou;

import android.content.*;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore.MediaColumns;
import android.provider.DocumentsContract;
import java.io.*;
import java.nio.file.Files;

/** Identify package format only. The system installer is responsible for trust and installation. */
final class ApkFiles {
    static Uri folder(String tree){
        if(tree.isEmpty())return DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
            "primary:"+DownloadService.FOLDER);
        Uri root=Uri.parse(tree);
        return DocumentsContract.buildDocumentUriUsingTree(root,DocumentsContract.getTreeDocumentId(root));
    }
    private static boolean zip(InputStream in)throws IOException{
        return in.read()=='P'&&in.read()=='K'&&in.read()==3&&in.read()==4;
    }
    private static String packageName(Context context,File file){
        try{
            PackageInfo info=context.getPackageManager().getPackageArchiveInfo(file.getPath(),0);
            return info==null||info.packageName==null||info.packageName.isEmpty()?null:info.packageName;
        }catch(RuntimeException malformed){return null;}
    }
    private static String stagedPackage(Context context,File file)throws IOException{
        try(InputStream in=new FileInputStream(file)){
            if(!zip(in))return null;
        }
        // Keep the staging pathname stable for partial downloads. Some parsers expect .apk.
        File alias=new File(file.getParentFile(),"check.apk");
        try{Files.createLink(alias.toPath(),file.toPath());}
        catch(IOException|UnsupportedOperationException e){return packageName(context,file);}
        try{return packageName(context,alias);}
        finally{Files.deleteIfExists(alias.toPath());}
    }
    static String resolve(Context context,File file,DownloadName hints,String original)throws IOException{
        return resolve(context,file,hints,original,"");
    }
    static String resolve(Context context,File file,DownloadName hints,String original,String custom)throws IOException{
        String name=hints.suggested(original);
        boolean forceApk="apk".equals(DownloadName.extension(DownloadName.clean(custom)));
        boolean claimed=hints.claimsApk(original)||forceApk;
        if(!claimed&&!DownloadName.mayLackSuffix(name))return DownloadName.customize(name,custom,false);
        if(DownloadName.extension(name).matches("apks|apkm|xapk|aab")){
            if(forceApk)throw new IOException("拆分安装包不能直接改为 APK");
            return DownloadName.customize(name,custom,false);
        }
        String pkg=stagedPackage(context,file);
        if(pkg!=null)return DownloadName.customize(hints.apk(original,pkg),custom,false);
        if(claimed){
            // A successful HTTP response can be a login page. A retry must fetch fresh bytes.
            Files.deleteIfExists(new File(file.getPath()+".resume").toPath());
            Files.deleteIfExists(file.toPath());
            throw new IOException("未识别到有效 APK，请检查下载链接");
        }
        return DownloadName.customize(name,custom,false);
    }

    static String displayName(ContentResolver resolver,Uri uri,String fallback){
        try(Cursor c=resolver.query(uri,new String[]{MediaColumns.DISPLAY_NAME},null,null,null)){
            if(c!=null&&c.moveToFirst()&&!c.isNull(0))return c.getString(0);
        }catch(RuntimeException ignored){}
        return fallback;
    }
    // Prefer the open file. Fall back to a private temporary .apk if the platform requires a suffix.
    private static String savedPackage(Context context,Uri uri,long size)throws IOException{
        ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(uri,"r");
        if(fd==null)throw new FileNotFoundException();
        try(BufferedInputStream in=new BufferedInputStream(new ParcelFileDescriptor.AutoCloseInputStream(fd))){
            in.mark(4);
            if(!zip(in))return null;
            String pkg=packageName(context,new File("/proc/self/fd/"+fd.getFd()));
            if(pkg!=null)return pkg;
            if(size>context.getCacheDir().getUsableSpace())throw new IOException("可用空间不足");
            in.reset();
            File tmp=File.createTempFile("check-",".apk",context.getCacheDir());
            try{
                try(OutputStream out=new FileOutputStream(tmp)){
                    byte[] buffer=new byte[131072];
                    int n;
                    while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                }
                return packageName(context,tmp);
            }finally{tmp.delete();}
        }
    }
    // Old history entries can predate the suffix MediaStore appended on a naming collision.
    static final class Review {
        final Uri uri;
        final String name,pkg,next;
        private final long size,modified;
        private static final String[] FIELDS={MediaColumns.DISPLAY_NAME,MediaColumns.SIZE,MediaColumns.DATE_MODIFIED};
        Review(Context context,Uri uri)throws IOException{
            this.uri=uri;
            try(Cursor c=context.getContentResolver().query(uri,FIELDS,null,null,null)){
                if(c==null||!c.moveToFirst())throw new FileNotFoundException();
                name=c.getString(0);size=c.getLong(1);modified=c.getLong(2);
            }
            pkg=DownloadName.mayLackSuffix(name)?savedPackage(context,uri,size):null;
            next=pkg==null?null:DownloadName.apkName(name,pkg);
        }
        void confirm(Context context,Runnable action){
            new android.app.AlertDialog.Builder(context).setTitle("修复 APK 后缀")
                .setMessage(name+"\n→ "+next+"\n\n包名 "+pkg+"\n同名时系统会自动编号。只修改文件名，不会安装应用。")
                .setNegativeButton("取消",null)
                .setPositiveButton("确认改名",(dialog,which)->action.run()).show();
        }
        String rename(ContentResolver resolver)throws IOException{
            try(Cursor c=resolver.query(uri,FIELDS,null,null,null)){
                if(next==null||c==null||!c.moveToFirst()||!name.equals(c.getString(0))
                        ||size!=c.getLong(1)||modified!=c.getLong(2))throw new IOException("文件已变化，请重新检查");
            }
            ContentValues values=new ContentValues();
            values.put(MediaColumns.DISPLAY_NAME,next);
            values.put(MediaColumns.MIME_TYPE,DownloadName.APK_MIME);
            if(resolver.update(uri,values,null,null)!=1)throw new IOException("系统未能修改文件名");
            return displayName(resolver,uri,next);
        }
    }
}
