package io.github.spinor001.xiugou;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;
import java.io.*;
import java.util.*;

/** One publication transaction per attachment or BT selection. Only create new files. */
final class TaskOutput {
    private final ContentResolver resolver;
    private final File journal;
    private final Uri tree;
    private Folder root;
    private final List<Uri> pending=new ArrayList<>();

    TaskOutput(Context context,SavedTask task)throws IOException{
        resolver=context.getContentResolver();
        journal=task.pending(context);
        tree=task.tree.isEmpty()?null:Uri.parse(task.tree);
        if(tree!=null){
            if(!"content".equals(tree.getScheme())||!DocumentsContract.isTreeUri(tree))
                throw new IOException("保存目录无效，请重新选择");
            boolean granted=false;
            for(UriPermission p:resolver.getPersistedUriPermissions()){
                if(p.getUri().equals(tree)&&p.isReadPermission()&&p.isWritePermission()){granted=true;break;}
            }
            if(!granted)throw new IOException("保存目录权限已失效，请重新授权或更换目录");
            Uri folder=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
            String[] columns={Document.COLUMN_MIME_TYPE,Document.COLUMN_FLAGS};
            try(Cursor info=resolver.query(folder,columns,null,null,null)){
                if(info==null||!info.moveToFirst()||!Document.MIME_TYPE_DIR.equals(info.getString(0)))
                    throw new IOException("保存目录不存在，请重新选择");
                if(!info.isNull(1)&&(info.getLong(1)&Document.FLAG_DIR_SUPPORTS_CREATE)==0)
                    throw new IOException("保存目录只读，请重新选择");
            }
        }
    }

    private final class Folder {
        final Uri uri;
        final Map<String,Uri> subdirs=new HashMap<>();
        final Map<String,Folder> opened=new HashMap<>();
        final Set<String> names=new HashSet<>(),ids=new HashSet<>();
        Folder(Uri uri)throws IOException{
            this.uri=uri;
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getDocumentId(uri));
            String[] columns={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE};
            try(Cursor rows=resolver.query(children,columns,null,null,null)){
                if(rows==null)throw new IOException("无法读取保存目录");
                while(rows.moveToNext()){
                    String id=rows.getString(0),name=rows.getString(1);
                    if(id==null)continue;
                    ids.add(id);
                    if(name==null)continue;
                    names.add(DownloadName.folded(name));
                    if(Document.MIME_TYPE_DIR.equals(rows.getString(2)))
                        subdirs.put(name,DocumentsContract.buildDocumentUriUsingTree(tree,id));
                }
            }
        }
        Folder child(String name)throws IOException{
            Folder folder=opened.get(name);
            if(folder==null){
                Uri child=subdirs.get(name);
                if(child==null)child=create(Document.MIME_TYPE_DIR,name);
                folder=new Folder(child);opened.put(name,folder);
            }
            return folder;
        }
        Uri create(String mime,String name)throws IOException{
            String candidate=DownloadName.available(name,Document.MIME_TYPE_DIR.equals(mime),names);
            Uri document=DocumentsContract.createDocument(resolver,uri,mime,candidate);
            if(document==null||!ids.add(DocumentsContract.getDocumentId(document)))
                throw new IOException("保存目录无法创建新文件");
            names.add(DownloadName.folded(candidate));
            return document;
        }
    }
    static String mime(String name){
        String ext=DownloadName.extension(name);
        String type="apk".equals(ext)?DownloadName.APK_MIME:MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return type==null?"application/octet-stream":type;
    }
    private Uri create(String relative)throws IOException{
        String[] path=relative.split("/",-1);
        for(int i=0;i<path.length;i++){
            path[i]=DownloadName.clean(path[i]);
            if(path[i].isEmpty())throw new IOException("保存路径无效");
        }
        String name=path[path.length-1];
        if(tree!=null){
            if(root==null)root=new Folder(DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree)));
            Folder folder=root;
            for(int i=0;i<path.length-1;i++)folder=folder.child(path[i]);
            return folder.create(mime(name),name);
        }
        StringBuilder location=new StringBuilder(DownloadService.FOLDER).append('/');
        for(int i=0;i<path.length-1;i++)location.append(path[i]).append('/');
        ContentValues v=new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME,name);
        v.put(MediaStore.MediaColumns.MIME_TYPE,mime(name));
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,location.toString());
        v.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,v);
        if(uri==null)throw new IOException("无法保存文件");
        return uri;
    }
    Uri save(File file,String relative,Transfer tx)throws IOException{
        tx.check();
        if(tree==null&&file.length()>file.getParentFile().getUsableSpace())
            throw new IOException("保存空间不足，请释放空间后重试");
        Uri uri=create(relative);
        pending.add(uri);
        // SAF does not expose IS_PENDING. Journal only the new, uncommitted IDs,
        // never a user-supplied filename or an existing document.
        try(FileOutputStream record=new FileOutputStream(journal,true);
            DataOutputStream log=new DataOutputStream(record)){
            log.writeUTF((tree==null?"":"saf:")+uri);
            record.getFD().sync();
        }
        try(InputStream in=new FileInputStream(file);OutputStream out=resolver.openOutputStream(uri,"w")){
            if(out==null)throw new IOException("无法写入保存目录");
            byte[] buf=new byte[131072];int n;
            while((n=in.read(buf))!=-1){tx.check();out.write(buf,0,n);}
        }
        return uri;
    }
    void commit()throws IOException{
        if(tree==null){
            ContentValues values=new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING,0);
            for(Uri uri:pending)if(resolver.update(uri,values,null,null)!=1)
                throw new IOException("无法发布文件");
        }
        if(journal.exists()&&!journal.delete())throw new IOException("无法完成写入记录");
        pending.clear();
    }
    private static boolean remove(ContentResolver resolver,Uri uri,boolean document,boolean recovery){
        try{
            if(document)return DocumentsContract.deleteDocument(resolver,uri);
            // On process recovery a previous batch may already be public. During
            // a failing commit we still own every fresh row in the current batch.
            resolver.delete(uri,recovery?MediaStore.MediaColumns.IS_PENDING+"=1":null,null);
            return true;
        }catch(FileNotFoundException absent){return true;}
        catch(RuntimeException e){return false;}
    }
    void abort(){
        if(pending.isEmpty())return;
        boolean ok=true;
        for(Uri uri:pending)ok&=remove(resolver,uri,tree!=null,false);
        pending.clear();
        if(ok)journal.delete();
    }
    static void clearPending(Context c,SavedTask task){
        File journal=task.pending(c);
        if(!journal.isFile())return;
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(journal)))){
            while(true){
                String entry=in.readUTF();
                boolean saf=entry.startsWith("saf:");
                Uri uri=Uri.parse(saf?entry.substring(4):entry);
                remove(c.getContentResolver(),uri,saf,true);
            }
        }catch(IOException endOrTruncated){/* preserve already committed files */}
        journal.delete();
    }
}
