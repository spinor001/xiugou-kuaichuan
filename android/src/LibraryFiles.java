package io.github.spinor001.xiugou;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import java.io.*;
import java.text.Normalizer;
import java.util.*;

/** Operations on a single recorded content URI. No raw storage paths or additional permissions. */
final class LibraryFiles implements LibraryIndex.Source {
    final Uri uri;
    final boolean document;
    final String name,folder;
    final long size,modified;
    private final ContentResolver resolver;

    LibraryFiles(ContentResolver resolver,String raw)throws IOException{
        this.resolver=resolver;
        uri=Uri.parse(raw);
        document=DocumentsContract.isTreeUri(uri);
        if(!"content".equals(uri.getScheme())||!document&&!MediaStore.AUTHORITY.equals(uri.getAuthority()))
            throw new IOException("该文件来源不支持管理");
        String[] fields=document?new String[]{Document.COLUMN_DISPLAY_NAME,Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,Document.COLUMN_MIME_TYPE}:
                new String[]{MediaColumns.DISPLAY_NAME,MediaColumns.SIZE,MediaColumns.DATE_MODIFIED,
                        MediaColumns.MIME_TYPE,MediaColumns.RELATIVE_PATH};
        try(Cursor c=resolver.query(uri,fields,null,null,null)){
            if(c==null||!c.moveToFirst())throw new IOException("文件已移走或目录授权已失效");
            name=c.getString(0);size=c.isNull(1)?-1:c.getLong(1);
            modified=c.isNull(2)?-1:c.getLong(2);
            folder=document?"":c.getString(4);
            if(name==null||Document.MIME_TYPE_DIR.equals(c.getString(3))||c.moveToNext())
                throw new IOException("无法确定目标文件");
        }
    }

    private void unchanged()throws IOException{
        LibraryFiles current=new LibraryFiles(resolver,uri.toString());
        if(!current.name.equals(name)||current.size!=size||current.modified!=modified)
            throw new IOException("文件已变化，请刷新后重新操作");
    }

    public String key(){return uri.toString();}
    public long bytes(){return size;}
    public String digest(LibraryIndex.Progress progress)throws IOException{
        String result;
        try(InputStream in=resolver.openInputStream(uri)){
            if(in==null)throw new IOException("无法读取文件");
            result=LibraryIndex.digest(in,size,progress);
        }
        unchanged();
        return result;
    }

    private static String normalized(String value){
        return Normalizer.normalize(value,Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
    private String parent(){
        try{
            DocumentsContract.Path path=DocumentsContract.findDocumentPath(resolver,uri);
            if(path!=null){
                List<String> ids=path.getPath();
                int last=ids.size()-1;
                if(last>0&&ids.get(last).equals(DocumentsContract.getDocumentId(uri)))return ids.get(last-1);
            }
        }catch(IOException|RuntimeException ignored){/* verify a root-level file via the child listing below */}
        return DocumentsContract.getTreeDocumentId(uri);
    }
    private void checkName(String requested)throws IOException{
        String id,where=null;
        String[] columns,args=null;
        Uri siblings;
        if(document){
            siblings=DocumentsContract.buildChildDocumentsUriUsingTree(uri,parent());
            columns=new String[]{Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME};
            id=DocumentsContract.getDocumentId(uri);
        }else{
            siblings=MediaStore.Files.getContentUri(MediaStore.getVolumeName(uri));
            columns=new String[]{MediaColumns._ID,MediaColumns.DISPLAY_NAME};
            where=MediaColumns.RELATIVE_PATH+"=?";
            args=new String[]{folder};
            id=uri.getLastPathSegment();
        }
        boolean found=false;
        String key=normalized(requested);
        try(Cursor c=resolver.query(siblings,columns,where,args,null)){
            if(c==null)throw new IOException("无法检查同名文件");
            while(c.moveToNext()){
                if(id.equals(c.getString(0))){found=true;continue;}
                if(!c.isNull(1)&&key.equals(normalized(c.getString(1))))
                    throw new IOException("该目录已有同名文件，请换个名称");
            }
        }
        if(!found)throw new IOException("无法确认当前目录，为避免覆盖已取消重命名");
    }
    Uri rename(String proposed)throws IOException{
        String next=LibraryIndex.rename(name,proposed);
        if(next.equals(name))return uri;
        checkName(next);
        unchanged();
        if(document){
            Uri result=DocumentsContract.renameDocument(resolver,uri,next);
            if(result==null)throw new IOException("目录不支持重命名");
            return result;
        }
        ContentValues values=new ContentValues();
        values.put(MediaColumns.DISPLAY_NAME,next);
        if(resolver.update(uri,values,MediaColumns.DISPLAY_NAME+"=?",new String[]{name})!=1)
            throw new IOException("未能重命名，请检查文件和权限");
        return uri;
    }
    void delete()throws IOException{
        unchanged();
        boolean ok=document?DocumentsContract.deleteDocument(resolver,uri):
                resolver.delete(uri,MediaColumns.DISPLAY_NAME+"=?",new String[]{name})==1;
        if(!ok)throw new IOException("文件未删除，请检查目录权限");
    }
}
