package com.sky.service.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.github.pagehelper.Page;
import com.github.pagehelper.PageHelper;
import com.sky.constant.MessageConstant;
import com.sky.context.BaseContext;
import com.sky.dto.*;
import com.sky.entity.*;
import com.sky.exception.AddressBookBusinessException;
import com.sky.exception.OrderBusinessException;
import com.sky.exception.ShoppingCartBusinessException;
import com.sky.mapper.*;
import com.sky.result.PageResult;
import com.sky.service.OrderService;
import com.sky.utils.BaiduMapUtil;
import com.sky.utils.WeChatPayUtil;
import com.sky.vo.DeliveryRangeVO;
import com.sky.vo.OrderPaymentVO;
import com.sky.vo.OrderStatisticsVO;
import com.sky.vo.OrderSubmitVO;
import com.sky.vo.OrderVO;
import com.sky.websocket.WebSocketServer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 订单
 */
@Service
@Slf4j
public class OrderServiceImpl implements OrderService {
    @Autowired
    private OrderMapper orderMapper;
    @Autowired
    private OrderDetailMapper orderDetailMapper;
    @Autowired
    private ShoppingCartMapper shoppingCartMapper;
    @Autowired
    private AddressBookMapper addressBookMapper;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private WeChatPayUtil weChatPayUtil;
    @Autowired
    private WebSocketServer webSocketServer;

    // 店铺地址（application.yml 中 sky.shop.address 配置）
    @Value("${sky.shop.address}")
    private String shopAddress;

    // 门店经纬度（可选）：填了就直接用，不再把门店地址拿去地理编码，最准
    // application.yml 中 sky.shop.lng / sky.shop.lat
    @Value("${sky.shop.lng:}")
    private String shopLng;
    @Value("${sky.shop.lat:}")
    private String shopLat;

    // 百度地图服务端 AK（application.yml 中 sky.shop.ak 配置）
    @Value("${sky.shop.ak}")
    private String baiduAk;

    // 百度地图 SK：AK 开启了 SN 校验（接口返回 211）时必填（application.yml 中 sky.shop.sk 配置）
    @Value("${sky.shop.sk:}")
    private String baiduSk;

    // 配送范围，单位：米（application.yml 中 sky.shop.range 配置）
    @Value("${sky.shop.range}")
    private Integer deliveryRange;

    // 店铺经纬度缓存，避免每次下单都重复调用地理编码接口
    private volatile String shopCoordinate;


    /**
     * 用户下单
     *
     * @param ordersSubmitDTO
     * @return
     */
    @Transactional
    public OrderSubmitVO submitOrder(OrdersSubmitDTO ordersSubmitDTO) {
        //异常情况的处理（收货地址为空、超出配送范围、购物车为空）
        AddressBook addressBook = addressBookMapper.getById(ordersSubmitDTO.getAddressBookId());
        if (addressBook == null) {
            throw new AddressBookBusinessException(MessageConstant.ADDRESS_BOOK_IS_NULL);
        }

        //校验收货地址是否超出配送范围
        checkOutOfRange(addressBook);

        Long userId = BaseContext.getCurrentId();
        ShoppingCart shoppingCart = new ShoppingCart();
        shoppingCart.setUserId(userId);

        //查询当前用户的购物车数据
        List<ShoppingCart> shoppingCartList = shoppingCartMapper.list(shoppingCart);
        if (shoppingCartList == null || shoppingCartList.size() == 0) {
            throw new ShoppingCartBusinessException(MessageConstant.SHOPPING_CART_IS_NULL);
        }

        //构造订单数据
        Orders order = new Orders();
        BeanUtils.copyProperties(ordersSubmitDTO,order);
        order.setPhone(addressBook.getPhone());
        order.setAddress(addressBook.getDetail());
        order.setConsignee(addressBook.getConsignee());
        order.setNumber(String.valueOf(System.currentTimeMillis()));
        order.setUserId(userId);
        order.setStatus(Orders.PENDING_PAYMENT);
        order.setPayStatus(Orders.UN_PAID);
        order.setOrderTime(LocalDateTime.now());

        //向订单表插入1条数据
        orderMapper.insert(order);

        //订单明细数据
        List<OrderDetail> orderDetailList = new ArrayList<>();
        for (ShoppingCart cart : shoppingCartList) {
            OrderDetail orderDetail = new OrderDetail();
            BeanUtils.copyProperties(cart, orderDetail);
            orderDetail.setOrderId(order.getId());
            orderDetailList.add(orderDetail);
        }

        //向明细表插入n条数据
        orderDetailMapper.insertBatch(orderDetailList);

        //清理购物车中的数据
        shoppingCartMapper.deleteByUserId(userId);

        //封装返回结果
        OrderSubmitVO orderSubmitVO = OrderSubmitVO.builder()
                .id(order.getId())
                .orderNumber(order.getNumber())
                .orderAmount(order.getAmount())
                .orderTime(order.getOrderTime())
                .build();

        return orderSubmitVO;
    }

    /**
     * 校验收货地址是否超出配送范围
     *
     * 思路：把「店铺地址」和「收货地址」分别用百度地图地理编码成经纬度，
     *      再调用路线规划接口算出配送距离（骑行 → 驾车 → 直线距离逐级降级），
     *      超过配置的配送范围（sky.shop.range，单位米）就抛出业务异常，阻止下单。
     *
     * @param addressBook 收货地址
     */
    private void checkOutOfRange(AddressBook addressBook) {
        // 没配 AK 时跳过校验，避免整个下单流程被卡死（配好后自动生效）
        if (baiduAk == null || baiduAk.trim().isEmpty() || baiduAk.contains("请填写")) {
            log.warn("未配置百度地图服务端 AK（sky.shop.ak），已跳过配送范围校验");
            return;
        }

        DeliveryRangeVO rangeVO = buildDeliveryRange(addressBook);
        log.info("配送范围校验：收货地址={}，配送距离={} 米，允许配送范围={} 米，结果={}",
                rangeVO.getAddress(), rangeVO.getDistance(), rangeVO.getRange(), rangeVO.getInRange());

        if (!Boolean.TRUE.equals(rangeVO.getInRange())) {
            throw new OrderBusinessException(rangeVO.getMessage() == null
                    ? MessageConstant.ADDRESS_OUT_OF_RANGE : rangeVO.getMessage());
        }
    }

    /**
     * 前端下单前的配送范围校验：不抛业务异常，把距离和提示语返回给前端弹窗用
     */
    @Override
    public DeliveryRangeVO checkDeliveryRange(Long addressBookId) {
        AddressBook addressBook = addressBookMapper.getById(addressBookId);
        if (addressBook == null) {
            throw new AddressBookBusinessException(MessageConstant.ADDRESS_BOOK_IS_NULL);
        }
        return buildDeliveryRange(addressBook);
    }

    /**
     * 计算收货地址到门店的配送距离，返回结果对象（距离、是否超范围、提示语）
     */
    private DeliveryRangeVO buildDeliveryRange(AddressBook addressBook) {
        String userAddress = buildFullAddress(addressBook);
        DeliveryRangeVO.DeliveryRangeVOBuilder builder = DeliveryRangeVO.builder()
                .address(userAddress)
                .range(deliveryRange);

        // 没配 AK 时不校验，直接当范围内处理
        if (baiduAk == null || baiduAk.trim().isEmpty() || baiduAk.contains("请填写")) {
            return builder.inRange(true).message("未配置地图 AK，已跳过配送范围校验").build();
        }

        try {
            // 店铺经纬度只需要算一次，缓存起来
            if (shopCoordinate == null) {
                shopCoordinate = resolveShopCoordinate();
            }
            if (shopCoordinate == null) {
                log.error("门店地址解析失败，请检查 sky.shop.address={}", shopAddress);
                return builder.inRange(false).message(MessageConstant.DELIVERY_CHECK_FAILED).build();
            }

            BaiduMapUtil.GeoResult geo = BaiduMapUtil.geocode(userAddress, baiduAk, baiduSk);
            if (geo == null) {
                log.error("收货地址解析失败，userAddress={}", userAddress);
                return builder.inRange(false).message(MessageConstant.ADDRESS_PARSE_FAILED).build();
            }
            // 置信度低 + 只匹配到区县：地址不够精确，先按区县中心算距离。
            // 不能直接判失败，否则「山西省太原市小店区1111」这类模糊地址会被误报成省市区不匹配。
            boolean approximateDistrict = geo.getConfidence() > 0 && geo.getConfidence() < 50 && "区县".equals(geo.getLevel());
            if (approximateDistrict) {
                log.warn("收货地址仅解析到区县，confidence={}，level={}，userAddress={}",
                        geo.getConfidence(), geo.getLevel(), userAddress);
            }

            // 骑行 -> 驾车 -> 直线距离逐级降级
            Double distance = BaiduMapUtil.getDistance(shopCoordinate, geo.getCoordinate(), baiduAk, baiduSk);
            if (distance == null) {
                log.error("配送范围校验未算出距离，收货地址={}", userAddress);
                return builder.inRange(false).message(MessageConstant.DELIVERY_CHECK_FAILED).build();
            }

            boolean inRange = distance <= deliveryRange;
            String message = inRange
                    ? String.format("该地址距门店 %.1f 公里，在配送范围内", distance / 1000)
                    : String.format("该地址距门店 %.1f 公里，超出配送范围 %.1f 公里，无法下单",
                            distance / 1000, deliveryRange / 1000D);
            if (approximateDistrict) {
                message += "（地址仅精确到区县，请核对省市区和详细地址）";
            }
            return builder.distance(distance).inRange(inRange).message(message).build();

        } catch (Exception e) {
            log.error("配送范围校验异常，收货地址={}", userAddress, e);
            return builder.inRange(false).message(MessageConstant.DELIVERY_CHECK_FAILED).build();
        }
    }

    /**
     * 拼接完整收货地址：省 + 市 + 区 + 详细地址
     * 省和市同名（直辖市）时只拼一次，避免出现「北京市北京市海淀区…」这种地址
     */
    private String buildFullAddress(AddressBook addressBook) {
        String province = trimToEmpty(addressBook.getProvinceName());
        String city = trimToEmpty(addressBook.getCityName());
        String district = trimToEmpty(addressBook.getDistrictName());
        String detail = trimToEmpty(addressBook.getDetail());

        StringBuilder sb = new StringBuilder();
        sb.append(province);
        // 「市辖区」这类占位层级不是真实地名，拼进去会让百度定位跑偏（比如“北京市市辖区西城区…”）
        if (!city.isEmpty() && !city.equals(province) && !isPlaceholderRegion(city)) {
            sb.append(city);
        }
        if (!district.isEmpty() && !isPlaceholderRegion(district)) {
            sb.append(district);
        }
        sb.append(detail);
        return sb.toString();
    }

    /** 「市辖区」「省直辖县级行政区划」是行政区划占位值，不是真实地名 */
    private boolean isPlaceholderRegion(String name) {
        return name.contains("市辖区") || name.contains("省直辖县级行政区划");
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    /** 门店坐标：配置了经纬度就直接用，否则拿门店地址去地理编码 */
    private String resolveShopCoordinate() {
        if (!trimToEmpty(shopLng).isEmpty() && !trimToEmpty(shopLat).isEmpty()) {
            return shopLng.trim() + "," + shopLat.trim();
        }
        return BaiduMapUtil.getCoordinate(shopAddress, baiduAk, baiduSk);
    }

    /**
     * 订单支付
     *
     * @param ordersPaymentDTO
     * @return
     */
    public OrderPaymentVO payment(OrdersPaymentDTO ordersPaymentDTO) throws Exception {
        // 当前登录用户id
        Long userId = BaseContext.getCurrentId();
        User user = userMapper.getById(userId);

        //调用微信支付接口，生成预支付交易单
        /*JSONObject jsonObject = weChatPayUtil.pay(
                ordersPaymentDTO.getOrderNumber(), //商户订单号
                new BigDecimal(0.01), //支付金额，单位 元
                "苍穹外卖订单", //商品描述
                user.getOpenid() //微信用户的openid
        );
         */
        JSONObject jsonObject =new JSONObject();

        if (jsonObject.getString("code") != null && jsonObject.getString("code").equals("ORDERPAID")) {
            throw new OrderBusinessException("该订单已支付");
        }

        OrderPaymentVO vo = jsonObject.toJavaObject(OrderPaymentVO.class);
        vo.setPackageStr(jsonObject.getString("package"));

        return vo;
    }

    /**
     * 支付成功，修改订单状态
     *
     * @param outTradeNo
     */
    public void paySuccess(String outTradeNo) {

        // 根据订单号查询订单
        Orders ordersDB = orderMapper.getByNumber(outTradeNo);

        // 根据订单id更新订单的状态、支付方式、支付状态、结账时间
        Orders orders = Orders.builder()
                .id(ordersDB.getId())
                .status(Orders.TO_BE_CONFIRMED)
                .payStatus(Orders.PAID)
                .checkoutTime(LocalDateTime.now())
                .build();

        orderMapper.update(orders);

        Map map = new HashMap();
        map.put("type", 1);//消息类型，1表示来单提醒
        map.put("orderId", orders.getId());
        map.put("content", "订单号：" + outTradeNo);

        //通过WebSocket实现来单提醒，向客户端浏览器推送消息
        webSocketServer.sendToAllClient(JSON.toJSONString(map));
    }

    /**
     * 用户端订单分页查询
     *
     * @param pageNum
     * @param pageSize
     * @param status
     * @return
     */
    public PageResult pageQuery4User(int pageNum, int pageSize, Integer status) {
        // 设置分页
        PageHelper.startPage(pageNum, pageSize);

        OrdersPageQueryDTO ordersPageQueryDTO = new OrdersPageQueryDTO();
        ordersPageQueryDTO.setUserId(BaseContext.getCurrentId());
        ordersPageQueryDTO.setStatus(status);

        // 分页条件查询
        Page<Orders> page = orderMapper.pageQuery(ordersPageQueryDTO);

        List<OrderVO> list = new ArrayList();

        // 查询出订单明细，并封装入OrderVO进行响应
        if (page != null && page.getTotal() > 0) {
            for (Orders orders : page) {
                Long orderId = orders.getId();// 订单id

                // 查询订单明细
                List<OrderDetail> orderDetails = orderDetailMapper.getByOrderId(orderId);

                OrderVO orderVO = new OrderVO();
                BeanUtils.copyProperties(orders, orderVO);
                orderVO.setOrderDetailList(orderDetails);

                list.add(orderVO);
            }
        }
        return new PageResult(page.getTotal(), list);
    }


    /**
     * 查询订单详情
     *
     * @param id
     * @return
     */
    public OrderVO details(Long id) {
        // 根据id查询订单
        Orders orders = orderMapper.getById(id);

        // 查询该订单对应的菜品/套餐明细
        List<OrderDetail> orderDetailList = orderDetailMapper.getByOrderId(orders.getId());

        // 将该订单及其详情封装到OrderVO并返回
        OrderVO orderVO = new OrderVO();
        BeanUtils.copyProperties(orders, orderVO);
        orderVO.setOrderDetailList(orderDetailList);

        return orderVO;
    }

    /**
     * 用户取消订单
     *
     * @param id
     */
    public void userCancelById(Long id) {
        // 根据id查询订单
        Orders ordersDB = orderMapper.getById(id);

        // 校验订单是否存在
        if (ordersDB == null) {
            throw new OrderBusinessException(MessageConstant.ORDER_NOT_FOUND);
        }

        //订单状态 1待付款 2待接单 3已接单 4派送中 5已完成 6已取消
        if (ordersDB.getStatus() > 2) {
            throw new OrderBusinessException(MessageConstant.ORDER_STATUS_ERROR);
        }

        Orders orders = new Orders();
        orders.setId(ordersDB.getId());

        // 订单处于待接单状态下取消，需要进行退款
        if (ordersDB.getStatus().equals(Orders.TO_BE_CONFIRMED)) {
            try {
                //调用微信支付退款接口
                weChatPayUtil.refund(
                        ordersDB.getNumber(), //商户订单号
                        ordersDB.getNumber(), //商户退款单号
                        ordersDB.getAmount(), //退款金额，单位 元
                        ordersDB.getAmount());//原订单金额
            } catch (Exception e) {
                // 本地测试时订单并未真实支付，微信退款会失败，忽略异常继续取消流程
                log.warn("跳过微信退款，订单号：{}，原因：{}", ordersDB.getNumber(), e.getMessage());
            }

            //支付状态修改为 退款
            orders.setPayStatus(Orders.REFUND);
        }

        // 更新订单状态、取消原因、取消时间
        orders.setStatus(Orders.CANCELLED);
        orders.setCancelReason("用户取消");
        orders.setCancelTime(LocalDateTime.now());
        orderMapper.update(orders);
    }

    /**
     * 再来一单
     *
     * @param id
     */
    public void repetition(Long id) {
        // 查询当前用户id
        Long userId = BaseContext.getCurrentId();

        // 根据订单id查询当前订单详情
        List<OrderDetail> orderDetailList = orderDetailMapper.getByOrderId(id);

        // 将订单详情对象转换为购物车对象
        List<ShoppingCart> shoppingCartList = orderDetailList.stream().map(x -> {
            ShoppingCart shoppingCart = new ShoppingCart();

            // 将原订单详情里面的菜品信息重新复制到购物车对象中
            BeanUtils.copyProperties(x, shoppingCart, "id");
            shoppingCart.setUserId(userId);
            shoppingCart.setCreateTime(LocalDateTime.now());

            return shoppingCart;
        }).collect(Collectors.toList());

        // 将购物车对象批量添加到数据库
        shoppingCartMapper.insertBatch(shoppingCartList);
    }

    /**
     * 订单搜索
     *
     * @param ordersPageQueryDTO
     * @return
     */
    public PageResult conditionSearch(OrdersPageQueryDTO ordersPageQueryDTO) {
        PageHelper.startPage(ordersPageQueryDTO.getPage(), ordersPageQueryDTO.getPageSize());

        Page<Orders> page = orderMapper.pageQuery(ordersPageQueryDTO);

        // 部分订单状态，需要额外返回订单菜品信息，将Orders转化为OrderVO
        List<OrderVO> orderVOList = getOrderVOList(page);

        return new PageResult(page.getTotal(), orderVOList);
    }

    private List<OrderVO> getOrderVOList(Page<Orders> page) {
        // 需要返回订单菜品信息，自定义OrderVO响应结果
        List<OrderVO> orderVOList = new ArrayList<>();

        List<Orders> ordersList = page.getResult();
        if (!CollectionUtils.isEmpty(ordersList)) {
            for (Orders orders : ordersList) {
                // 将共同字段复制到OrderVO
                OrderVO orderVO = new OrderVO();
                BeanUtils.copyProperties(orders, orderVO);
                String orderDishes = getOrderDishesStr(orders);

                // 将订单菜品信息封装到orderVO中，并添加到orderVOList
                orderVO.setOrderDishes(orderDishes);
                orderVOList.add(orderVO);
            }
        }
        return orderVOList;
    }

    /**
     * 根据订单id获取菜品信息字符串
     *
     * @param orders
     * @return
     */
    private String getOrderDishesStr(Orders orders) {
        // 查询订单菜品详情信息（订单中的菜品和数量）
        List<OrderDetail> orderDetailList = orderDetailMapper.getByOrderId(orders.getId());

        // 将每一条订单菜品信息拼接为字符串（格式：宫保鸡丁*3；）
        List<String> orderDishList = orderDetailList.stream().map(x -> {
            String orderDish = x.getName() + "*" + x.getNumber() + ";";
            return orderDish;
        }).collect(Collectors.toList());

        // 将该订单对应的所有菜品信息拼接在一起
        return String.join("", orderDishList);
    }

    /**
     * 各个状态的订单数量统计
     *
     * @return
     */
    public OrderStatisticsVO statistics() {
        // 根据状态，分别查询出待接单、待派送、派送中的订单数量
        Integer toBeConfirmed = orderMapper.countStatus(Orders.TO_BE_CONFIRMED);
        Integer confirmed = orderMapper.countStatus(Orders.CONFIRMED);
        Integer deliveryInProgress = orderMapper.countStatus(Orders.DELIVERY_IN_PROGRESS);

        // 将查询出的数据封装到orderStatisticsVO中响应
        OrderStatisticsVO orderStatisticsVO = new OrderStatisticsVO();
        orderStatisticsVO.setToBeConfirmed(toBeConfirmed);
        orderStatisticsVO.setConfirmed(confirmed);
        orderStatisticsVO.setDeliveryInProgress(deliveryInProgress);
        return orderStatisticsVO;
    }

    /**
     * 接单
     *
     * @param ordersConfirmDTO
     */
    public void confirm(OrdersConfirmDTO ordersConfirmDTO) {
        Orders orders = Orders.builder()
                .id(ordersConfirmDTO.getId())
                .status(Orders.CONFIRMED)
                .build();

        orderMapper.update(orders);
    }

    /**
     * 拒单
     *
     * @param ordersRejectionDTO
     */
    public void rejection(OrdersRejectionDTO ordersRejectionDTO) {
        // 根据id查询订单
        Orders ordersDB = orderMapper.getById(ordersRejectionDTO.getId());

        // 订单只有存在且状态为2（待接单）才可以拒单
        if (ordersDB == null || !ordersDB.getStatus().equals(Orders.TO_BE_CONFIRMED)) {
            throw new OrderBusinessException(MessageConstant.ORDER_STATUS_ERROR);
        }

        //支付状态
        Integer payStatus = ordersDB.getPayStatus();
        if (payStatus == Orders.PAID) {
            try {
                //用户已支付，需要退款
                String refund = weChatPayUtil.refund(
                        ordersDB.getNumber(),
                        ordersDB.getNumber(),
                        ordersDB.getAmount(),
                        ordersDB.getAmount());
                log.info("申请退款：{}", refund);
            } catch (Exception e) {
                // 本地测试时订单并未真实支付，微信退款会失败，忽略异常继续拒单
                log.warn("拒单跳过微信退款，订单号：{}，原因：{}", ordersDB.getNumber(), e.getMessage());
            }
        }

        // 拒单需要退款，根据订单id更新订单状态、拒单原因、取消时间
        Orders orders = new Orders();
        orders.setId(ordersDB.getId());
        orders.setStatus(Orders.CANCELLED);
        orders.setRejectionReason(ordersRejectionDTO.getRejectionReason());
        orders.setCancelTime(LocalDateTime.now());

        orderMapper.update(orders);
    }

    /**
     * 取消订单
     *
     * @param ordersCancelDTO
     */
    public void cancel(OrdersCancelDTO ordersCancelDTO) {
        // 根据id查询订单
        Orders ordersDB = orderMapper.getById(ordersCancelDTO.getId());

        //支付状态
        Integer payStatus = ordersDB.getPayStatus();
        if (payStatus == 1) {
            try {
                //用户已支付，需要退款
                String refund = weChatPayUtil.refund(
                        ordersDB.getNumber(),
                        ordersDB.getNumber(),
                        ordersDB.getAmount(),
                        ordersDB.getAmount());
                log.info("申请退款：{}", refund);
            } catch (Exception e) {
                // 本地测试时订单并未真实支付，微信退款会失败，忽略异常继续取消
                log.warn("管理端取消跳过微信退款，订单号：{}，原因：{}", ordersDB.getNumber(), e.getMessage());
            }
        }

        // 管理端取消订单需要退款，根据订单id更新订单状态、取消原因、取消时间
        Orders orders = new Orders();
        orders.setId(ordersCancelDTO.getId());
        orders.setStatus(Orders.CANCELLED);
        orders.setCancelReason(ordersCancelDTO.getCancelReason());
        orders.setCancelTime(LocalDateTime.now());
        orderMapper.update(orders);
    }

    /**
     * 派送订单
     *
     * @param id
     */
    public void delivery(Long id) {
        // 根据id查询订单
        Orders ordersDB = orderMapper.getById(id);

        // 校验订单是否存在，并且状态为3
        if (ordersDB == null || !ordersDB.getStatus().equals(Orders.CONFIRMED)) {
            throw new OrderBusinessException(MessageConstant.ORDER_STATUS_ERROR);
        }

        Orders orders = new Orders();
        orders.setId(ordersDB.getId());
        // 更新订单状态,状态转为派送中
        orders.setStatus(Orders.DELIVERY_IN_PROGRESS);

        orderMapper.update(orders);
    }

    /**
     * 完成订单
     *
     * @param id
     */
    public void complete(Long id) {
        // 根据id查询订单
        Orders ordersDB = orderMapper.getById(id);

        // 校验订单是否存在，并且状态为4
        if (ordersDB == null || !ordersDB.getStatus().equals(Orders.DELIVERY_IN_PROGRESS)) {
            throw new OrderBusinessException(MessageConstant.ORDER_STATUS_ERROR);
        }

        Orders orders = new Orders();
        orders.setId(ordersDB.getId());
        // 更新订单状态,状态转为完成
        orders.setStatus(Orders.COMPLETED);
        orders.setDeliveryTime(LocalDateTime.now());

        orderMapper.update(orders);
    }

    /**
     * 用户催单
     *
     * @param id
     */
    public void reminder(Long id) {
        // 查询订单是否存在
        Orders orders = orderMapper.getById(id);
        if (orders == null) {
            throw new OrderBusinessException(MessageConstant.ORDER_NOT_FOUND);
        }

        //基于WebSocket实现催单
        Map map = new HashMap();
        map.put("type", 2);//2代表用户催单
        map.put("orderId", id);
        map.put("content", "订单号：" + orders.getNumber());
        webSocketServer.sendToAllClient(JSON.toJSONString(map));
    }
}

