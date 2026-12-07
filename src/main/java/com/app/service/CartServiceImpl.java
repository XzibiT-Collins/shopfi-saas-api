package com.app.service;

import com.app.dto.cart.CartResponse;
import com.app.dto.cart_item.request.PopulateCartItemRequest;
import com.app.events.CartTimesEvent;
import com.app.exception.BadRequestException;
import com.app.exception.PartialSuccessException;
import com.app.exception.ResourceNotFoundException;
import com.app.mapper.CartMapper;
import com.app.model.Cart;
import com.app.model.Product;
import com.app.model.User;
import com.app.repository.ProductRepository;
import com.app.service.interfaces.CartItemService;
import com.app.service.interfaces.CartService;
import com.app.utils.AuthUserUtil;
import com.app.utils.CartUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class CartServiceImpl implements CartService {
    private final CartRemoval cartRemoval;
    private final AuthUserUtil authUserUtil;
    private final CartItemService cartItemService;
    private final CartUtil cartUtil;
    private final ProductRepository productRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final EffectivePriceService effectivePriceService;

    @Transactional
    @Override
    public CartResponse getCart() {
        Cart myCart = cartUtil.getCurrentUserCartWithItems();
        return CartMapper.toCartResponse(myCart, effectivePriceService);
    }

    @Transactional
    @Override
    public void clearCart() {
        User currentUser = authUserUtil.getCurrentUser();
        // CAT-04: cart row lock first, then every line, then the row (CartRemoval): the lock order of every cart writer
        cartRemoval.deleteCartOfUser(currentUser.getId());
        log.info("User: {} cleared their cart", currentUser.getFullName());
    }

    @Override
    public CartResponse populateCartFromLocalStorage(PopulateCartItemRequest requestList) {
        List<String> failedItems = new ArrayList<>();
        requestList.cartItems().forEach(item -> {
            try{
                cartItemService.addItemToCart(item);
            } catch (BadRequestException | ResourceNotFoundException e) {
                String productName = productRepository.findById(item.productId())
                        .map(Product::getName)
                        .orElse("Product ID " + item.productId());
                failedItems.add(productName + ": " + e.getMessage());
            }
            eventPublisher.publishEvent(CartTimesEvent.builder().productId(item.productId()).build());
        });

        if(!failedItems.isEmpty()){
            throw new PartialSuccessException("Some items could not be added to cart", failedItems);
        }
        // CAT-02: no transaction here on purpose (each item above commits or fails on its own), so the cart is re-read
        // with its items and products in one query: mapping it no longer walks lazy proxies after the session closed
        return CartMapper.toCartResponse(cartUtil.getCurrentUserCartWithItems(), effectivePriceService);
    }
}
