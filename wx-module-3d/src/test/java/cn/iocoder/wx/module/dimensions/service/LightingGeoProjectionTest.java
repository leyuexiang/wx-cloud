package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static java.lang.Math.*;
import static org.junit.jupiter.api.Assertions.*;

/** 使用最小局部模型独立验证椭球坐标、欧拉角奇点、母版矩阵与历史身份，无需外部构建物。 */
class LightingGeoProjectionTest {
    private final ObjectMapper json=new ObjectMapper();

    private ObjectNode local(double x,double y,double z,double rotation) {
        var transform=json.createObjectNode().put("kind","local");
        transform.putArray("position").add(x).add(y).add(z);
        transform.putArray("rotation").add(0).add(0).add(rotation);
        transform.putArray("scale").add(1).add(1).add(1);
        return transform;
    }

    private JsonNode project(double lon,double lat,double heading,ObjectNode transform,double origin) {
        var body=json.createObjectNode().put("headingDegrees",heading);
        body.putObject("geoAnchor").put("longitude",lon).put("latitude",lat).put("height",500);
        var three=json.createObjectNode();
        three.putArray("objects").addObject().set("transform",transform);
        var deps=json.createObjectNode();
        LightingGeoProjection.convert(body,three,deps,json.createObjectNode().put("defaultLongitude",origin));
        assertEquals(origin,three.at("/baseConfig/coordinateSystem/defaultLongitude").asDouble());
        assertEquals(lon,deps.at("/lightingTemplate/geoAnchor/longitude").asDouble());
        return three.at("/objects/0/transform");
    }

    /** 跨越经度界线的远距离偏移仍需还原到原锚点切平面，而不能按经纬度比例近似。 */
    @Test void highLatitudeAndLongRangeAreIndependentOfMapOrigin() {
        var t=project(179.95,85,0,local(25000,30,-4000,0),0);
        assertEquals(t,project(179.95,85,0,local(25000,30,-4000,0),102));
        double lat=toRadians(t.path("latitude").asDouble()),lon=toRadians(t.path("longitude").asDouble());
        double n=6378137/sqrt(1-0.0066943799901413165*pow(sin(lat),2));
        double east=(n+t.path("height").asDouble())*cos(lat)*sin(lon-toRadians(179.95));
        assertEquals(25000,east,0.0001);
        assertTrue(t.path("longitude").asDouble()<0);
        assertTrue(t.path("height").asDouble()>530);
        assertThrows(ServiceException.class,()->project(0,91,0,local(0,0,0,0),0));
        assertThrows(ServiceException.class,()->project(0,0,45,local(0,0,0,0),0));
    }

    /** 和网页逆算公式逐项比较，四元数及其整体取负视作同一姿态。 */
    @ParameterizedTest @ValueSource(doubles={-90,0,90})
    void singularPitchRetainsOrientation(double degrees) {
        var t=project(104.0668,30.5728,90,local(0,0,0,toRadians(degrees)),0);
        var q=t.path("orientationQuaternion");
        double h=-t.path("heading").asDouble()/2,p=-t.path("pitch").asDouble()/2,r=t.path("roll").asDouble()/2;
        double[] expected={cos(h)*cos(p)*sin(r)-sin(h)*sin(p)*cos(r),cos(h)*sin(p)*cos(r)+sin(h)*cos(p)*sin(r),
                sin(h)*cos(p)*cos(r)-cos(h)*sin(p)*sin(r),cos(h)*cos(p)*cos(r)+sin(h)*sin(p)*sin(r)};
        double dot=0;
        for (int i=0;i<4;i++) dot+=expected[i]*q.get(i).asDouble();
        assertEquals(1,abs(dot),1e-12);
        assertEquals(500,t.path("height").asDouble(),1e-6);
    }

    @Test void bakedMatrixRejectsChangedPositionRotationAndScale() throws Exception {
        JsonNode matrix=json.readTree("[1,0,0,0,0,1,0,0,0,0,1,0,1,2,3,1]");
        var t=local(1,2,3,0);
        assertDoesNotThrow(()->LightingSourceVerifier.requireBakedTransform(t,matrix));
        assertThrows(ServiceException.class,()->LightingSourceVerifier.requireBakedTransform(local(1.01,2,3,0),matrix));
        assertThrows(ServiceException.class,()->LightingSourceVerifier.requireBakedTransform(local(1,2,3,PI/2),matrix));
        // 逐分量都小于阈值，但同列总偏差已越界，必须和播放器一致拒绝。
        var drift=json.readTree("[1,0,0,0,0,1,0,0,0,0,1,0,1.000008,2.000008,3,1]");
        var perspective=json.readTree("[1,0,0,0,0,1,0,0,0,0,1,0,1,2,3,0.999999]");
        assertThrows(ServiceException.class,()->LightingSourceVerifier.requireBakedTransform(t,drift));
        assertThrows(ServiceException.class,()->LightingSourceVerifier.requireBakedTransform(t,perspective));
        t.withArray("scale").set(0,json.getNodeFactory().numberNode(2));
        assertThrows(ServiceException.class,()->LightingSourceVerifier.requireBakedTransform(t,matrix));
    }

    @Test void webAnchorEquivalentNumbersDoNotRelaxFrozenVersionCheck() throws Exception {
        var original=json.readTree("""
                {"geoAnchor":{"longitude":10,"latitude":20,"height":500.0},"templateVersionNo":1,"platformManifests":{}}
                """);
        var copy=(ObjectNode)original.deepCopy();
        copy.withObjectProperty("geoAnchor").put("height",500);
        assertTrue(Dim3dSceneService.sameLighting(copy,original));
        assertFalse(Dim3dSceneService.sameLighting(copy.deepCopy().put("templateVersionNo",2),original));
        copy.withObjectProperty("geoAnchor").put("height",501);
        assertFalse(Dim3dSceneService.sameLighting(copy,original));
    }
}
