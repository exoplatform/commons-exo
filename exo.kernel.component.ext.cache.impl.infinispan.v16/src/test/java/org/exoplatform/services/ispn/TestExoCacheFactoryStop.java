/*
 * Copyright (C) 2026 eXo Platform SAS.
 *
 * This is free software; you can redistribute it and/or modify it
 * under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation; either version 2.1 of
 * the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this software; if not, write to the Free
 * Software Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA
 * 02110-1301 USA, or see the FSF site: http://www.fsf.org.
 */
package org.exoplatform.services.ispn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.configuration.parsing.ConfigurationBuilderHolder;
import org.infinispan.factories.GlobalComponentRegistry;
import org.infinispan.lifecycle.ComponentStatus;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachemanagerlistener.annotation.CacheStopped;
import org.infinispan.notifications.cachemanagerlistener.event.CacheStoppedEvent;
import org.infinispan.remoting.transport.Transport;
import org.infinispan.remoting.transport.jgroups.JGroupsTransport;
import org.jgroups.Event;
import org.jgroups.JChannel;
import org.jgroups.conf.ProtocolStackConfigurator;
import org.jgroups.stack.Protocol;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.configuration.ConfigurationManager;
import org.exoplatform.services.cache.ExoCache;
import org.exoplatform.services.cache.ExoCacheConfig;
import org.exoplatform.services.cache.ExoCacheInitException;
import org.exoplatform.services.cache.impl.infinispan.ExoCacheFactoryImpl;

/**
 * A stopped cache factory releases the fork of every one of its cache managers, so that the node leaves the cluster
 * even when the stop of one of them fails, and leaves the forks of the others on the shared channel.
 */
public class TestExoCacheFactoryStop
{
   private static final String PROPERTY_PREFIX = "exo.service.cluster.jgroups.";

   private static final String SYNC_TEMPLATE   = "jar:/conf/cache/infinispan/cluster/cache-config.xml";

   private static final String ASYNC_TEMPLATE  = "jar:/conf/cache/infinispan/cluster/cache-async-config.xml";

   private static final String LOCAL_TEMPLATE  = "jar:/conf/cache/infinispan/local/cache-config.xml";

   private final List<ExoCacheFactoryImpl> factories = new ArrayList<>();

   private final List<FailingCacheManager> failing   = new ArrayList<>();

   private int[]                           ports;

   private int                             mainChannels;

   @Before
   public void setUp() throws Exception
   {
      ports = TestSharedJGroupsTransport.freePorts(2);
      System.setProperty("exo.cluster.partition.name", "factory-stop-test");
      PropertyManager.refresh();
      mainChannels = SharedJGroupsTransport.getMainChannelCount();
   }

   @After
   public void tearDown()
   {
      Thread.interrupted();
      for (FailingCacheManager manager : failing)
      {
         manager.stopForReal();
      }
      for (ExoCacheFactoryImpl factory : factories)
      {
         factory.stop();
      }
      System.clearProperty("exo.cluster.partition.name");
      System.clearProperty("exo.cluster.node.name");
      for (String name : System.getProperties().stringPropertyNames())
      {
         if (name.startsWith(PROPERTY_PREFIX))
         {
            System.clearProperty(name);
         }
      }
      PropertyManager.refresh();
   }

   @Test
   public void testAFactoryStoppedByAnInterruptedThreadReleasesEveryFork() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      ExoCache<Serializable, Object> kept = createCache(factory("other", "node1", 0), "kept");
      // The other factory's cluster: its member on another node
      ExoCache<Serializable, Object> peer = createCache(factory("other", "node2", 1), "kept");
      TestSharedJGroupsTransport.waitForMembers(cache(kept), 2);
      List<DefaultCacheManager> managers = managers(factory);
      assertEquals(2, managers.size());

      Thread.currentThread().interrupt();
      stop(factory);

      assertTrue("The interrupt is set again", Thread.interrupted());
      assertStopped(managers);
      // One main channel for each node: the other factory of node1 keeps the one of node1
      assertEquals(mainChannels + 2, SharedJGroupsTransport.getMainChannelCount());
      kept.put("key", "value");
      assertEquals("value", peer.get("key"));
      TestSharedJGroupsTransport.waitForMembers(cache(kept), 2);

      // A factory stopped again has nothing left to release
      factory.stop();
      assertEquals(mainChannels + 2, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAnInterruptRaisedByTheStopOfOneManagerDoesNotFailTheNextOnes() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      // The main manager stops first
      DefaultCacheManager main = mainManager(factory);
      DefaultCacheManager async = field(factory, "asyncCacheManager");
      main.addListener(new InterruptOnCacheStop());

      stop(factory);

      assertTrue("The interrupt is left set", Thread.interrupted());
      assertEquals(ComponentStatus.TERMINATED, async.getStatus());
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAManagerWhoseStopFailsHasItsForkReleasedAndNoOtherOne() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      ExoCache<Serializable, Object> kept = createCache(factory("other", "node1", 0), "kept");
      // The other factory's cluster: its member on another node
      ExoCache<Serializable, Object> peer = createCache(factory("other", "node2", 1), "kept");
      TestSharedJGroupsTransport.waitForMembers(cache(kept), 2);
      List<DefaultCacheManager> managers = managers(factory);
      FailingCacheManager broken = addFailingManager(factory, new IllegalStateException("The manager does not stop"));
      JChannel channel = channel(broken);
      assertEquals(mainChannels + 2, SharedJGroupsTransport.getMainChannelCount());

      stop(factory);

      assertTrue(channel.isClosed());
      assertStopped(managers);
      // One main channel for each node: the other factory of node1 keeps the one of node1
      assertEquals(mainChannels + 2, SharedJGroupsTransport.getMainChannelCount());
      kept.put("key", "value");
      assertEquals("value", peer.get("key"));
      TestSharedJGroupsTransport.waitForMembers(cache(kept), 2);
      assertFalse(Thread.currentThread().isInterrupted());
   }

   @Test
   public void testAnInterruptConsumedByTheStopOfAManagerIsSetAgain() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      addFailingManager(factory, new InterruptedException());

      stop(factory);

      assertTrue("The interrupt is set again", Thread.interrupted());
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAnInterruptRaisedByAFailingStopDoesNotReachTheRelease() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      FailingCacheManager broken = addFailingManager(factory, new IllegalStateException("The manager does not stop"));
      broken.interrupting = true;
      Disconnections disconnections = new Disconnections(0);
      disconnections.watch(channel(broken));

      stop(factory);

      assertTrue(disconnections.failures.get() < 0);
      assertFalse("The channels disconnect uninterrupted", disconnections.interrupted.get());
      assertTrue("The interrupt is set again", Thread.interrupted());
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAChannelThatCannotBeDisconnectedIsReleased() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      List<DefaultCacheManager> managers = managers(factory);
      // Once when the transport of the main manager disconnects, which then does not close the channel, and once when
      // the factory closes it
      Disconnections disconnections = new Disconnections(2);
      disconnections.watch(channel(mainManager(factory)));

      stop(factory);

      assertTrue("Both disconnections of the main manager's channel failed", disconnections.failures.get() <= 0);
      assertStopped(managers);
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAManagerWhoseChannelCannotBeReadDoesNotKeepTheNextOnesRunning() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      List<DefaultCacheManager> managers = managers(factory);
      // The one the factory stops first, stopped already, as by another thread: its components cannot be read
      mainManager(factory).stop();

      stop(factory);

      assertStopped(managers);
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testTheOtherManagersAreStoppedBeforeAnErrorIsThrownAndTheInterruptSetAgain() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("portal", "node1", 0);
      List<DefaultCacheManager> managers = managers(factory);
      Error one = new LinkageError("The manager does not stop");
      Error other = new LinkageError("The other manager does not stop");
      // Two of them: whichever the factory stops first, the other one is stopped after it
      addFailingManager(factory, "failing", one);
      addFailingManager(factory, "failingToo", other);

      Thread.currentThread().interrupt();
      LinkageError thrown = assertThrows(LinkageError.class, () -> stop(factory));

      assertTrue("The interrupt is set again", Thread.interrupted());
      assertStopped(managers);
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
      assertEquals(1, thrown.getSuppressed().length);
      assertEquals(Set.of(one, other), Set.of(thrown, thrown.getSuppressed()[0]));
   }

   @Test
   public void testASecondStopEndsWhenTheFirstOneWasInterruptedMidway() throws Exception
   {
      ExoCacheFactoryImpl factory = factory("twice", "node1", 0);
      DefaultCacheManager main = mainManager(factory);
      // Interrupted as it stops one cache, the manager fails on the next one and never ends stopping
      createCache(factory, "second");
      main.addListener(new InterruptOnCacheStop());
      stop(factory);
      assertTrue("The interrupt is set again", Thread.interrupted());
      assertEquals(ComponentStatus.STOPPING, main.getStatus());

      Thread second = new Thread(factory::stop);
      second.setDaemon(true);
      second.start();
      second.join(TimeUnit.SECONDS.toMillis(30));

      assertFalse("The second stop ends", second.isAlive());
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAFailingConstructorReleasesTheForkOfTheMainManager() throws Exception
   {
      assertThrows(ExoCacheInitException.class, () -> factoryReadingTheAsyncTemplate(() -> {
         // Once the main cache manager is started
         Thread.currentThread().interrupt();
         return InputStream.nullInputStream();
      }));

      assertTrue("The interrupt is set again", Thread.interrupted());
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAConstructorFailingWithAnErrorReleasesTheForkOfTheMainManager() throws Exception
   {
      LinkageError error = new LinkageError("The asynchronous cache manager does not start");

      LinkageError thrown = assertThrows(LinkageError.class, () -> factoryReadingTheAsyncTemplate(() -> {
         throw error;
      }));

      assertSame(error, thrown);
      assertEquals(mainChannels, SharedJGroupsTransport.getMainChannelCount());
   }

   @Test
   public void testAFactoryWithoutClusterStopsItsManagers() throws Exception
   {
      PortalContainer container = PortalContainer.getInstance();
      ExoCacheFactoryImpl factory =
         new ExoCacheFactoryImpl(new ExoContainerContext(container, "local"),
                                 LOCAL_TEMPLATE,
                                 null,
                                 container.getComponentInstanceOfType(ConfigurationManager.class));
      factories.add(factory);
      factory.createCache(config("local", org.exoplatform.services.cache.CacheMode.LOCAL));
      List<DefaultCacheManager> managers = managers(factory);
      assertEquals(1, managers.size());

      stop(factory);

      assertStopped(managers);
   }

   /**
    * A factory of a node on the shipped TCP stack, the factories of one port sharing its main channel, with a cache on
    * each of its two managers.
    */
   private ExoCacheFactoryImpl factory(String contextName, String nodeName, int node) throws Exception
   {
      // The stack and the node name are read as the factory starts its cache managers
      TestSharedJGroupsTransport.stack(ports[node], ports);
      System.setProperty("exo.cluster.node.name", nodeName);
      PortalContainer container = PortalContainer.getInstance();
      ExoCacheFactoryImpl factory =
         new ExoCacheFactoryImpl(new ExoContainerContext(container, contextName),
                                 SYNC_TEMPLATE,
                                 ASYNC_TEMPLATE,
                                 container.getComponentInstanceOfType(ConfigurationManager.class));
      factories.add(factory);
      createCache(factory, "sync-" + contextName);
      ExoCacheConfig async = config("async-" + contextName, org.exoplatform.services.cache.CacheMode.ASYNCREPLICATION);
      factory.createCache(async);
      return factory;
   }

   /**
    * Builds a factory of node1 whose read of the asynchronous template, made once the main cache manager is started, is
    * replaced by the given one.
    */
   private ExoCacheFactoryImpl factoryReadingTheAsyncTemplate(Supplier<InputStream> asyncTemplate) throws Exception
   {
      TestSharedJGroupsTransport.stack(ports[0], ports);
      System.setProperty("exo.cluster.node.name", "node1");
      PortalContainer container = PortalContainer.getInstance();
      ConfigurationManager configManager = container.getComponentInstanceOfType(ConfigurationManager.class);
      ConfigurationManager replacing = (ConfigurationManager)Proxy.newProxyInstance(
         ConfigurationManager.class.getClassLoader(),
         new Class<?>[] {ConfigurationManager.class},
         (proxy, method, args) -> {
            if ("getInputStream".equals(method.getName()) && ASYNC_TEMPLATE.equals(args[0]))
            {
               assertEquals(mainChannels + 1, SharedJGroupsTransport.getMainChannelCount());
               return asyncTemplate.get();
            }
            return method.invoke(configManager, args);
         });
      return new ExoCacheFactoryImpl(new ExoContainerContext(container, "portal"), SYNC_TEMPLATE, ASYNC_TEMPLATE, replacing);
   }

   /**
    * Stops a factory as a test does, which the tear down must not stop again: a manager whose stop failed never ends
    * stopping.
    */
   private void stop(ExoCacheFactoryImpl factory)
   {
      factories.remove(factory);
      factory.stop();
   }

   private static ExoCache<Serializable, Object> createCache(ExoCacheFactoryImpl factory, String name) throws Exception
   {
      return factory.createCache(config(name, org.exoplatform.services.cache.CacheMode.REPLICATION));
   }

   private static ExoCacheConfig config(String name, org.exoplatform.services.cache.CacheMode mode)
   {
      ExoCacheConfig config = new ExoCacheConfig();
      config.setName(name);
      config.setMaxSize(100);
      config.setLiveTime(600);
      config.setCacheMode(mode);
      return config;
   }

   /**
    * Adds to a factory a manager on the shared channel whose stop throws before it closes anything.
    */
   private FailingCacheManager addFailingManager(ExoCacheFactoryImpl factory, Throwable failure) throws Exception
   {
      return addFailingManager(factory, "failing", failure);
   }

   private FailingCacheManager addFailingManager(ExoCacheFactoryImpl factory, String name, Throwable failure)
      throws Exception
   {
      ProtocolStackConfigurator stack = TestSharedJGroupsTransport.stack(ports[0], ports);
      ConfigurationBuilderHolder holder = new ConfigurationBuilderHolder();
      GlobalConfigurationBuilder global = holder.getGlobalConfigurationBuilder();
      global.cacheManagerName(name).jmx().enabled(false);
      global.transport()
            .defaultTransport()
            .clusterName(name)
            .nodeName("node1")
            .addProperty(JGroupsTransport.CHANNEL_CONFIGURATOR, new SharedJGroupsChannelConfigurator(stack, "node1"));
      holder.newConfigurationBuilder(name).clustering().cacheMode(CacheMode.REPL_SYNC);
      FailingCacheManager manager = new FailingCacheManager(holder, failure);
      failing.add(manager);
      manager.getCache(name);
      TestExoCacheFactoryStop.<Map<String, DefaultCacheManager>> field(factory, "mappingGlobalConfigCacheManager")
                             .put(name, manager);
      return manager;
   }

   private static void assertStopped(List<DefaultCacheManager> managers)
   {
      for (DefaultCacheManager manager : managers)
      {
         assertEquals(ComponentStatus.TERMINATED, manager.getStatus());
      }
   }

   private static List<DefaultCacheManager> managers(ExoCacheFactoryImpl factory) throws Exception
   {
      return new ArrayList<>(TestExoCacheFactoryStop.<Map<String, DefaultCacheManager>> field(factory,
                                                                                               "mappingGlobalConfigCacheManager")
                                                    .values());
   }

   private static DefaultCacheManager mainManager(ExoCacheFactoryImpl factory) throws Exception
   {
      return field(factory, "cacheManager");
   }

   @SuppressWarnings("unchecked")
   private static <T> T field(ExoCacheFactoryImpl factory, String name) throws Exception
   {
      Field field = ExoCacheFactoryImpl.class.getDeclaredField(name);
      field.setAccessible(true);
      return (T)field.get(factory);
   }

   private static org.infinispan.Cache<?, ?> cache(ExoCache<Serializable, Object> cache) throws Exception
   {
      Field field = org.exoplatform.services.cache.impl.infinispan.AbstractExoCache.class.getDeclaredField("cache");
      field.setAccessible(true);
      return (org.infinispan.Cache<?, ?>)field.get(cache);
   }

   private static JChannel channel(DefaultCacheManager manager)
   {
      return ((JGroupsTransport)GlobalComponentRegistry.componentOf(manager, Transport.class)).getChannel();
   }

   /**
    * Interrupts the thread that stops a cache of a manager.
    */
   @Listener
   public static class InterruptOnCacheStop
   {
      @CacheStopped
      public void stopped(CacheStoppedEvent event)
      {
         Thread.currentThread().interrupt();
      }
   }

   /**
    * Fails a given number of the disconnections that go through it, and tells whether one of them was made by an
    * interrupted thread.
    */
   private static final class Disconnections extends Protocol
   {
      private final AtomicInteger failures;

      private final AtomicBoolean interrupted = new AtomicBoolean();

      private Disconnections(int failures)
      {
         this.failures = new AtomicInteger(failures);
      }

      /**
       * Goes below the stack that the forks of a channel share, which passes its events straight to the protocol below.
       */
      private void watch(JChannel fork)
      {
         Protocol stack = fork.getProtocolStack();
         setDownProtocol(stack.getDownProtocol());
         stack.setDownProtocol(this);
      }

      @Override
      public Object down(Event event)
      {
         if (event.getType() == Event.DISCONNECT)
         {
            if (Thread.currentThread().isInterrupted())
            {
               interrupted.set(true);
            }
            if (failures.getAndDecrement() > 0)
            {
               throw new IllegalStateException("The channel does not disconnect");
            }
         }
         return down_prot.down(event);
      }
   }

   private static final class FailingCacheManager extends DefaultCacheManager
   {
      private final Throwable failure;

      /** Whether a failing stop also interrupts its thread. */
      private boolean         interrupting;

      private FailingCacheManager(ConfigurationBuilderHolder holder, Throwable failure)
      {
         super(holder, true);
         this.failure = failure;
      }

      @Override
      public boolean stop(long timeout, TimeUnit unit) throws InterruptedException
      {
         if (interrupting)
         {
            Thread.currentThread().interrupt();
         }
         if (failure instanceof InterruptedException interrupted)
         {
            throw interrupted;
         }
         if (failure instanceof RuntimeException runtime)
         {
            throw runtime;
         }
         if (failure instanceof Error error)
         {
            throw error;
         }
         return super.stop(timeout, unit);
      }

      /**
       * Stops the threads of the manager, which its failing stop left running.
       */
      private void stopForReal()
      {
         stop();
      }
   }
}
