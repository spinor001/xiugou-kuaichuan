package io.github.spinor001.xiugou;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import org.w3c.dom.Node;

/** Host-JVM round trip with independent ImageIO decoding and exact pixel checks. */
public class GifCopyTest {
    static int delay(Node tree){
        if(tree.getNodeName().equals("GraphicControlExtension"))
            return Integer.parseInt(tree.getAttributes().getNamedItem("delayTime").getNodeValue());
        for(Node child=tree.getFirstChild();child!=null;child=child.getNextSibling()){
            int found=delay(child);
            if(found>=0)return found;
        }
        return -1;
    }
    static void test(int w,int h,int frames,int channels)throws Exception{
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        GifCopy.Encoder encoder=new GifCopy.Encoder(out,w,h);
        Random random=new Random(31);
        int[][] data=new int[frames][w*h];
        for(int i=0;i<frames;i++){
            for(int j=0;j<w*h;j++){
                int n=random.nextInt(channels);
                data[i][j]=0xff000000|((n&0xe0)<<16)|((n&0x1c)<<11)|((n&3)<<6);
            }
            encoder.frame(data[i],GifCopy.delay(i,5000,frames));
        }
        encoder.end();
        ImageReader reader=ImageIO.getImageReadersByFormatName("gif").next();
        try(ImageInputStream input=ImageIO.createImageInputStream(new ByteArrayInputStream(out.toByteArray()))){
            reader.setInput(input);
            if(reader.getNumImages(true)!=frames)throw new AssertionError("count");
            int total=0;
            for(int i=0;i<frames;i++){
                BufferedImage image=reader.read(i);
                if(!Arrays.equals(image.getRGB(0,0,w,h,null,0,w),data[i]))throw new AssertionError("pixels "+i);
                int d=delay(reader.getImageMetadata(i).getAsTree("javax_imageio_gif_image_1.0"));
                if(d!=GifCopy.delay(i,5000,frames))throw new AssertionError("delay "+i);
                total+=d;
            }
            if(total!=500)throw new AssertionError("duration");
        }finally{reader.dispose();}
        System.out.println(w+" × "+h+", "+channels+" colors, "+frames+" frames, 5 s OK");
    }
    public static void main(String[] args)throws Exception{
        test(1,1,5,1);
        test(45,39,60,13);
        test(320,240,10,256);
    }
}
