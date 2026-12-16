package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import static java.lang.Math.*;

/**
 * 沿用引擎 GeoCoordinateConverter 的世界大地坐标系（WGS84）椭球参数。
 * 模板使用东、天、北的米制坐标，网页地理姿态为东、北、天中的四元数。
 * 所有位置先在锚点切平面旋转再变换至地心地固坐标，避免在高纬度用经度近似距离。
 */
final class LightingGeoProjection {
    private static final double A=6378137.0, B=6356752.314245179, E2=1-B*B/(A*A), EP2=(A*A-B*B)/(B*B);

    private LightingGeoProjection() {}

    /** 以投影所用的双精度数值固定经纬高顺序。重试和投影共用校验，不接受多余字段。 */
    static ObjectNode anchor(JsonNode body) {
        var value=body.path("geoAnchor");
        double lon=number(value.path("longitude")),lat=number(value.path("latitude")),height=number(value.path("height"));
        if (!value.isObject() || value.size()!=3 || abs(lon)>180 || abs(lat)>90) throw invalid();
        // 负零与零表示同一坐标。保持首版常用的双精度表示，兼容已登记的请求摘要。
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("longitude",lon==0?0:lon).put("latitude",lat==0?0:lat).put("height",height==0?0:height);
    }

    static int heading(JsonNode body) {
        double value=number(body.path("headingDegrees"));
        if (value!=0 && value!=90) throw invalid();
        return (int)value;
    }

    static void convert(JsonNode body,ObjectNode three,ObjectNode dependencies,ObjectNode coordinates) {
        var anchor=anchor(body);
        double lon=anchor.get("longitude").doubleValue(),lat=anchor.get("latitude").doubleValue();
        double height=anchor.get("height").doubleValue();
        int heading=heading(body);
        var lighting=dependencies.withObjectProperty("lightingTemplate");
        lighting.set("geoAnchor",anchor);
        lighting.put("headingDegrees",heading);
        var base=three.withObjectProperty("baseConfig");
        // 默认地理原点独立于模板锚点。坐标系只描述场景本身，锚点用于运行时恢复烘焙参考系。
        base.set("coordinateSystem",coordinates);
        base.withObjectProperty("settings").withObjectProperty("three").withObjectProperty("gis").put("originConfigured",true);
        double lambda=toRadians(lon),phi=toRadians(lat),theta=toRadians(heading);
        double s=sin(phi),c=cos(phi),sl=sin(lambda),cl=cos(lambda),sh=sin(theta),ch=cos(theta);
        double n=A/sqrt(1-E2*s*s), radial=(n+height)*c,vertical=(n*(1-E2)+height)*s;
        Quaternion origin=Quaternion.frame(lambda,phi).multiply(Quaternion.z(-theta));
        for (var object:three.path("objects")) {
            var transform=object.path("transform");
            if (!(object instanceof ObjectNode node) || node.has("parentInstanceId") || !"local".equals(transform.path("kind").asText())) throw invalid();
            var p=vector(transform.path("position"));var r=vector(transform.path("rotation"));
            var scale=vector(transform.path("scale"));
            double east=p[0]*ch+p[2]*sh,north=-p[0]*sh+p[2]*ch;
            double k=radial+c*p[1]-s*north;
            double x=k*cl-sl*east,y=k*sl+cl*east,z=vertical+s*p[1]+c*north;
            double h=hypot(x,y),beta=atan2(z*A,h*B),sb=sin(beta),cb=cos(beta);
            double longitude=atan2(y,x),latitude=atan2(z+EP2*B*sb*sb*sb,h-E2*A*cb*cb*cb);
            // 通过椭球法向投影求高程，避免极点附近除以接近零的纬度余弦。
            double sinLat=sin(latitude);
            double altitude=h*cos(latitude)+z*sinLat-A*sqrt(1-E2*sinLat*sinLat);
            if (!Double.isFinite(altitude)) throw invalid();
            var local=Quaternion.x(r[0]).multiply(Quaternion.y(r[1])).multiply(Quaternion.z(r[2]));
            var mapped=new Quaternion(-local.x,-local.z,-local.y,local.w);
            var q=Quaternion.frame(longitude,latitude).inverse().multiply(origin).multiply(mapped);
            var out=node.putObject("transform").put("kind","geo").put("longitude",toDegrees(longitude))
                    .put("latitude",toDegrees(latitude)).put("height",altitude).put("altitudeMode","absolute");
            // 俯仰达到正负九十度时，航向和滚转不能独立还原。固定滚转为零，
            // 用四元数的合角保留实际姿态，避免两个趋近零的反正切参数放大舍入误差。
            double sinPitch=max(-1,min(1,2*(q.w*q.y-q.z*q.x)));
            boolean pole=abs(sinPitch)>1-1e-14;
            out.put("heading",pole ? -2*atan2(q.z,q.w) : -atan2(2*(q.w*q.z+q.x*q.y),1-2*(q.y*q.y+q.z*q.z)));
            out.put("pitch",pole ? -copySign(PI/2,sinPitch) : -asin(sinPitch));
            out.put("roll",pole ? 0 : atan2(2*(q.w*q.x+q.y*q.z),1-2*(q.x*q.x+q.y*q.y)));
            out.putArray("orientationQuaternion").add(q.x).add(q.y).add(q.z).add(q.w);
            out.putArray("scale").add(scale[0]).add(scale[1]).add(scale[2]);
        }
    }

    /** 先按网页内禀 XYZ 转角生成局部姿态，再补偿锚点和模型实际所在地的切平面夹角。 */
    private record Quaternion(double x,double y,double z,double w) {
        static Quaternion x(double a){return new Quaternion(sin(a/2),0,0,cos(a/2));}
        static Quaternion y(double a){return new Quaternion(0,sin(a/2),0,cos(a/2));}
        static Quaternion z(double a){return new Quaternion(0,0,sin(a/2),cos(a/2));}
        static Quaternion frame(double lon,double lat){return z(lon+PI/2).multiply(x(PI/2-lat));}
        Quaternion inverse(){return new Quaternion(-x,-y,-z,w);}
        Quaternion multiply(Quaternion b){
            return new Quaternion(w*b.x+x*b.w+y*b.z-z*b.y,w*b.y-x*b.z+y*b.w+z*b.x,
                    w*b.z+x*b.y-y*b.x+z*b.w,w*b.w-x*b.x-y*b.y-z*b.z);
        }
    }
    private static double[] vector(JsonNode value) {
        if (!value.isArray() || value.size()!=3) throw invalid();
        return new double[]{number(value.get(0)),number(value.get(1)),number(value.get(2))};
    }
    private static double number(JsonNode value) {
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) throw invalid();
        return value.doubleValue();
    }
    private static ServiceException invalid(){return new ServiceException(400,"地理光照模板锚点、朝向或局部变换无效");}
}
