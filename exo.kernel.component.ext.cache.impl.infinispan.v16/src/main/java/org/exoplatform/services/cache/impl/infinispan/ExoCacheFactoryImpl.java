/*
 * Copyright (C) 2010 eXo Platform SAS.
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
package org.exoplatform.services.cache.impl.infinispan;

import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.configuration.ConfigurationManager;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;
import org.exoplatform.services.cache.ExoCache;
import org.exoplatform.services.cache.ExoCacheConfig;
import org.exoplatform.services.cache.ExoCacheFactory;
import org.exoplatform.services.cache.ExoCacheInitException;
import org.exoplatform.services.cache.impl.infinispan.generic.GenericExoCacheCreator;
import org.exoplatform.services.ispn.Utils;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.infinispan.Cache;
import org.infinispan.commons.CacheException;
import org.infinispan.commons.TimeoutException;
import org.infinispan.commons.dataconversion.MediaType;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.global.GlobalConfiguration;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.configuration.parsing.ConfigurationBuilderHolder;
import org.infinispan.configuration.parsing.ParserRegistry;
import org.infinispan.eviction.EvictionStrategy;
import org.infinispan.factories.GlobalComponentRegistry;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.remoting.transport.Transport;
import org.infinispan.remoting.transport.jgroups.JGroupsTransport;
import org.jgroups.JChannel;
import org.picocontainer.Startable;

import java.io.InputStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * This class is the Infinispan implementation of the {@link org.exoplatform.services.cache.ExoCacheFactory}
 * 
 * @author <a href="mailto:nicolas.filotto@exoplatform.com">Nicolas Filotto</a>
 * @version $Id$
 *
 */
public class ExoCacheFactoryImpl implements ExoCacheFactory, Startable {

   /**
    * The logger
    */
   private static final Log LOG = ExoLogger.getLogger(ExoCacheFactoryImpl.class);

   /**
    * Set to {@code false} to start a replicated cache built from a template without waiting for its peers' entries.
    */
   public static final String REPLICATED_STATE_TRANSFER = "exo.cache.cluster.replication.statetransfer";

   /**
    * The message id of the timeout Infinispan raises when the initial state transfer of a cache outlasts its
    * state-transfer timeout.
    */
   static final String INITIAL_STATE_TRANSFER_TIMEOUT = "ISPN000658:";

   /**
    * The initial parameter key that defines the full path of the configuration template
    */
   private static final String CACHE_CONFIG_TEMPLATE_KEY = "cache.config.template";

   /**
    * The initial parameter key that defines the full path of the optional async configuration template
    */
   private static final String CACHE_ASYNC_TEMPLATE_KEY  = "cache.async.config.template";

   /**
    * The current {@link ExoContainerContext}
    */
   private final ExoContainerContext ctx;

   /**
    * The configuration manager that allows us to retrieve a configuration file in several different
    * manners
    */
   private final ConfigurationManager configManager;

   /**
    * The {@link DefaultCacheManager} used for all sync cache regions
    */
   private final DefaultCacheManager cacheManager;

   /**
    * The {@link DefaultCacheManager} used for all async cache regions
    */
   private final DefaultCacheManager asyncCacheManager;

   /**
    * Set by the first call of {@link #stop()}
    */
   private final AtomicBoolean stopped = new AtomicBoolean();

   /**
    * The mapping between the configuration types and the creators
    */
   private final Map<Class<? extends ExoCacheConfig>, ExoCacheCreator> mappingConfigTypeCreators =
      new HashMap<Class<? extends ExoCacheConfig>, ExoCacheCreator>();

   /**
    * The mapping between the implementations and the creators. This is mainly used for backward compatibility
    */
   private final Map<String, ExoCacheCreator> mappingImplCreators = new HashMap<String, ExoCacheCreator>();

   /**
    * The mapping between the cache names and the configuration paths
    */
   private final Map<String, String> mappingCacheNameConfig = new HashMap<String, String>();

   /**
    * The mapping between the cluster name and the cache managers
    */
   private final Map<String, DefaultCacheManager> mappingGlobalConfigCacheManager =
      new HashMap<String, DefaultCacheManager>();

   /**
    * The default creator
    */
   private final ExoCacheCreator defaultCreator = new GenericExoCacheCreator();

   public ExoCacheFactoryImpl(ExoContainerContext ctx, InitParams params, ConfigurationManager configManager)
      throws ExoCacheInitException
   {
      this(ctx, getValueParam(params, CACHE_CONFIG_TEMPLATE_KEY), getValueParam(params, CACHE_ASYNC_TEMPLATE_KEY), configManager);
   }

   public ExoCacheFactoryImpl(ExoContainerContext ctx, String cacheConfigTemplate, String cacheAsyncConfigTemplate, ConfigurationManager configManager)
      throws ExoCacheInitException
   {
      this.ctx = ctx;
      this.configManager = configManager;
      if (cacheConfigTemplate == null)
      {
         throw new IllegalArgumentException("The parameter '" + CACHE_CONFIG_TEMPLATE_KEY + "' must be set");
      }
      // Initialize the main cache manager
      this.cacheManager = initCacheManager(cacheConfigTemplate);

      // Started with the main one, not on the first asynchronous cache: in cluster mode, its channel is a fork of the
      // channel the node shares, whose oldest member coordinates the fork and must therefore have it
      try
      {
         this.asyncCacheManager = cacheAsyncConfigTemplate == null ? null : initCacheManager(cacheAsyncConfigTemplate);
      }
      catch (ExoCacheInitException | RuntimeException | Error e)
      {
         // No instance will be stopped: release the channel of the main one
         stopCacheManagers(List.of(cacheManager));
         throw e;
      }
   }

   /**
    * Initializes the {@link DefaultCacheManager}
    * @throws ExoCacheInitException if the cache manager cannot be initialized
    */
   private DefaultCacheManager initCacheManager(final String cacheConfigTemplate) throws ExoCacheInitException
   {
      ConfigurationBuilderHolder holder = parseConfiguration(cacheConfigTemplate);
      configureCacheManager(holder.getGlobalConfigurationBuilder(), cacheConfigTemplate);
      Utils.configureJmx(holder.getGlobalConfigurationBuilder());
      DefaultCacheManager cacheManager;
      try
      {
         // Create the CacheManager from the new configuration
         cacheManager = new DefaultCacheManager(holder, true);
      }
      catch (RuntimeException e) //NOSONAR
      {
         throw new ExoCacheInitException(
             "Cannot initialize the CacheManager corresponding to the configuration '" + cacheConfigTemplate
                 + "'", e);
      }
      // Register the main cache manager
      mappingGlobalConfigCacheManager.put(cacheManager.getCacheManagerConfiguration().transport().clusterName(),
                                          cacheManager);
      return cacheManager;
   }

   /**
    * Reads and parses an Infinispan configuration file
    * @param configurationPath the path of the file, as the {@link ConfigurationManager} resolves it
    * @throws ExoCacheInitException if the file cannot be found, read or parsed
    */
   private ConfigurationBuilderHolder parseConfiguration(String configurationPath) throws ExoCacheInitException
   {
      InputStream is;
      try
      {
         is = configManager.getInputStream(configurationPath);
      }
      catch (Exception e)//NOSONAR
      {
         throw new ExoCacheInitException("The configuration of the CacheManager cannot be loaded from '"
                                             + configurationPath + "'", e);
      }
      if (is == null)
      {
         throw new ExoCacheInitException("The configuration of the CacheManager cannot be found at '"
                                             + configurationPath + "'");
      }
      try (InputStream input = is)
      {
         ParserRegistry parser = new ParserRegistry(Thread.currentThread().getContextClassLoader());
         return parser.parse(input, MediaType.APPLICATION_XML);
      }
      catch (Exception e) //NOSONAR
      {
         throw new ExoCacheInitException("Cannot parse the configuration '" + configurationPath + "'", e);
      }
   }

   /**
    * Configure the cache manager
    * 
    * @param configBuilder the configuration builder on which we applied all the required changes
    * @param configurationPath the path of the Infinispan configuration
    * @throws ExoCacheInitException
    */
   private void configureCacheManager(GlobalConfigurationBuilder configBuilder, String configurationPath)
      throws ExoCacheInitException
   {
      GlobalConfiguration config = configBuilder.build();
      // Configure the marshaller, which sets the deserialization filter of JGroups before any channel is created
      Utils.configureSerialization(configBuilder, configurationPath);
      // Configure JGroups
      configureJGroups(config, configBuilder);
      // Configure the name of the cache manager
      configBuilder.cacheManagerName(config.cacheManagerName() + "_" + ctx.getName());
   }

   /**
    * If some JGoups properties has been set, it will load the configuration and set
    * the cluster name by adding as suffix the name of the {@link ExoContainerContext}
    * 
    * @param config the global configuration from which the JGroups config will be extracted
    * @param configBuilder the related configuration builder
    * @throws ExoCacheInitException if any exception occurs while configuring JGroups
    */
   private void configureJGroups(GlobalConfiguration config, GlobalConfigurationBuilder configBuilder)
      throws ExoCacheInitException
   {
      if (loadJGroupsConfig(config, configBuilder))
      {
         // The JGroups Config could be loaded which means that the configuration is for a cluster
         configBuilder.transport().clusterName(config.transport().clusterName() + "-" + ctx.getName());
      }
   }

   /**
    * Load the JGroups configuration file thanks to the {@link ConfigurationManager}
    * @param config the global configuration from which the JGroups config will be extracted
    * @param configBuilder the related configuration builder
    * @return <code>true</code> if the JGoups config could be loaded successfully, 
    * <code>false</code> if there were no JGroups config to load
    * @throws ExoCacheInitException if the JGroups config could not be loaded
    */
   private boolean loadJGroupsConfig(GlobalConfiguration config, GlobalConfigurationBuilder configBuilder)
      throws ExoCacheInitException
   {
      return Utils.loadJGroupsConfig(configManager, config, configBuilder);
   }

   /**
    * To create a new cache instance according to the given configuration, we follow the steps below:
    * 
    * We first try to find if a specific location of the cache configuration has been defined thanks
    * to an external component plugin of type ExoCacheFactoryConfigPlugin. If so we use the default cache
    * configuration defined in this file otherwise we use the default cache configuration defined in
    * "${CACHE_CONFIG_TEMPLATE_KEY}"
    */
   @SuppressWarnings({"rawtypes", "unchecked"})
   public ExoCache<Serializable, Object> createCache(final ExoCacheConfig config) throws ExoCacheInitException
   {
      final String region = config.getName();
      String CacheConfig = mappingCacheNameConfig.get(region);
      if (CacheConfig == null && config.isDistributed())
      {
         throw new ExoCacheInitException("The cache '" + region + "' is configured as distributed, which is no longer"
            + " supported: configure it as local, replicated, or invalidated, synchronous or asynchronous.");
      }
      final String customConfig =  CacheConfig;
      final ExoCache<Serializable, Object> eXoCache;
      final DefaultCacheManager cacheManager;
      try
      {
         final ConfigurationBuilder confBuilder = new ConfigurationBuilder();
         if (customConfig != null)
         {
            // A custom configuration has been set
            if (LOG.isInfoEnabled())
               LOG.info("A custom configuration has been set for the cache '" + region + "'.");
            cacheManager = getCustomCacheManager(region, customConfig);
            confBuilder.read(cacheManager.getDefaultCacheConfiguration());
         }
         else
         {
            cacheManager = (config.isAsync() && asyncCacheManager != null) ? this.asyncCacheManager : this.cacheManager;
            // No custom configuration has been found, a configuration template will be used 
            if (LOG.isInfoEnabled())
               LOG.info("The configuration template will be used for the cache '" + region + "'.");
            confBuilder.read(cacheManager.getDefaultCacheConfiguration());
            if (!config.isRepicated())
            {
               // The cache is local
               confBuilder.clustering().cacheMode(CacheMode.LOCAL);
            }
            else if (!config.isInvalidated())
            {
               configureStateTransfer(confBuilder);
            }
         }
         // Reset the configuration to avoid conflicts
         resetConfiguration(confBuilder);
         final ExoCacheCreator creator = getExoCacheCreator(config);
         // Create the cache
         eXoCache = creator.create(config, confBuilder, new Callable<Cache<Serializable, Object>>()
         {
            public Cache<Serializable, Object> call() throws Exception
            {
               cacheManager.defineConfiguration(region, confBuilder.build());
               // create and start the cache
               try
               {
                  return cacheManager.getCache(region);
               }
               catch (CacheException e)
               {
                  if (!isStateTransferTimeout(e))
                  {
                     throw e;
                  }
                  return startWithoutWaitingForStateTransfer(cacheManager, region, confBuilder, e);
               }
            }
         });
      }
      catch (Exception e) //NOSONAR
      {
         throw new ExoCacheInitException("The cache '" + region + "' could not be initialized", e);
      }
      return eXoCache;
   }

   /**
    * Tells the timeout of the initial state transfer (Infinispan's {@code ISPN000658}) from any other timeout of a
    * cache start, such as the join request of the node timing out ({@code ISPN000476}): starting the region again
    * without waiting for the transfer would join again, and is no remedy for a node that the cluster does not answer.
    */
   static boolean isStateTransferTimeout(Throwable e)
   {
      for (Throwable t = e; t != null; t = t.getCause())
      {
         if (t instanceof TimeoutException && t.getMessage() != null
            && t.getMessage().startsWith(INITIAL_STATE_TRANSFER_TIMEOUT))
         {
            return true;
         }
      }
      return false;
   }

   /**
    * The initial state transfer of a region did not complete within the state-transfer timeout, and Infinispan stopped
    * the cache it was starting, which left the cluster with it and abandoned that transfer. The region is started
    * again from a new definition that does not wait for its transfer: the restarted cache joins again and a new
    * transfer fills it in the background. The cache manager forgets the failed start of a region at its next
    * {@code getCache} (it removes the failed future and creates the cache again), and
    * {@code undefineConfiguration} accepts the old definition because no running cache uses it. Left as it is, the
    * kernel's cache service would keep the failed task and return no cache for this region until the node restarts.
    */
   private Cache<Serializable, Object> startWithoutWaitingForStateTransfer(DefaultCacheManager cacheManager,
                                                                           String region,
                                                                           ConfigurationBuilder confBuilder,
                                                                           CacheException cause)
   {
      LOG.warn("The initial state transfer of the cache '{}' did not complete within the state-transfer timeout ({} ms):"
         + " the cache starts again without the entries of the other nodes, which a new transfer fills in the background.",
               region,
               confBuilder.build().clustering().stateTransfer().timeout(),
               cause);
      cacheManager.undefineConfiguration(region);
      confBuilder.clustering().stateTransfer().awaitInitialTransfer(false);
      cacheManager.defineConfiguration(region, confBuilder.build());
      return cacheManager.getCache(region);
   }

   /**
    * Gives the cache manager of a custom configuration, created on its first region: the regions of the
    * configurations of the same cluster name share it.
    */
   private DefaultCacheManager getCustomCacheManager(String region, String customConfig) throws ExoCacheInitException
   {
      // Load the configuration
      ConfigurationBuilderHolder holder = parseConfiguration(customConfig);
      GlobalConfigurationBuilder configBuilder = holder.getGlobalConfigurationBuilder();
      // Configure JGroups since it could affect the state of the Global Config
      configureCacheManager(configBuilder, customConfig);
      GlobalConfiguration gc = configBuilder.build();

      // Check if a CacheManager with the same GlobalConfiguration exists
      DefaultCacheManager currentCacheManager = mappingGlobalConfigCacheManager.get(gc.transport().clusterName());
      if (currentCacheManager == null)
      {
         // Use a different cache manager name to prevent naming conflict
         configBuilder.cacheManagerName(gc.cacheManagerName() + "_" + region + "_" + ctx.getName());
         Utils.configureJmx(configBuilder);
         // No cache manager has been defined so far for this Cache Configuration
         currentCacheManager = new DefaultCacheManager(holder, true);
         // We register this new cache manager
         mappingGlobalConfigCacheManager.put(gc.transport().clusterName(), currentCacheManager);
      }
      return currentCacheManager;
   }

   /**
    * Add a list of creators to register
    * @param plugin the plugin that contains the creators
    */
   public void addCreator(ExoCacheCreatorPlugin plugin)
   {
      final List<ExoCacheCreator> creators = plugin.getCreators();
      for (ExoCacheCreator creator : creators)
      {
         mappingConfigTypeCreators.put(creator.getExpectedConfigType(), creator);
         Set<String> implementations = creator.getExpectedImplementations();
         if (implementations == null)
         {
            throw new IllegalArgumentException("The set of implementations cannot be null");
         }
         for (String imp : implementations)
         {
            mappingImplCreators.put(imp, creator);
         }
      }
   }

   /**
    * Add a list of custom configuration to register
    * @param plugin the plugin that contains the configs
    */
   public void addConfig(ExoCacheFactoryConfigPlugin plugin)
   {
      final Map<String, String> configs = plugin.getConfigs();
      mappingCacheNameConfig.putAll(configs);
   }

   /**
    * Starts the cache managers of the custom configurations, as the asynchronous one starts with the factory: in
    * cluster mode, the channel of such a manager is a fork of the channel the node shares, whose oldest member
    * coordinates the fork and must therefore have it. A configuration that fails here fails again when one of its
    * caches is created.
    */
   @Override
   public void start() {
     for (Map.Entry<String, String> config : mappingCacheNameConfig.entrySet())
     {
       try
       {
         getCustomCacheManager(config.getKey(), config.getValue());
       }
       catch (ExoCacheInitException | RuntimeException e)
       {
         LOG.error("The cache manager of the custom configuration of the cache '{}' could not be started",
                   config.getKey(), e);
       }
     }
   }

   /**
    * Stops every cache manager of the factory, the main one first, the asynchronous and custom ones being mapped to
    * their cluster names, so that each releases its channel, a fork of the channel the node shares in cluster mode,
    * which closes with its last fork. A manager that fails to stop neither keeps the others running nor keeps its
    * channel. Only the first call stops them: a second one would wait for a manager whose stop was interrupted.
    */
   @Override
   public void stop() {
     if (!stopped.compareAndSet(false, true)) {
       return;
     }
     Set<DefaultCacheManager> cacheManagers = Collections.newSetFromMap(new IdentityHashMap<>());
     List<DefaultCacheManager> stopOrder = new ArrayList<>();
     if (cacheManager != null && cacheManagers.add(cacheManager)) {
       stopOrder.add(cacheManager);
     }
     for (DefaultCacheManager manager : mappingGlobalConfigCacheManager.values()) {
       if (cacheManagers.add(manager)) {
         stopOrder.add(manager);
       }
     }
     stopCacheManagers(stopOrder);
   }

   /**
    * Stops cache managers one after the other. A manager whose stop leaves the channel of its transport open, because
    * it failed or because the channel could not be disconnected, has it closed here: a fork of the shared channel left
    * open keeps the node in the cluster. An interrupt of the thread, which fails the stop of a manager holding a cache,
    * is cleared for the work and set again before returning. An {@link Error} thrown by a stop does not keep the others
    * running either: it is rethrown after their stops, the later ones added to it as suppressed.
    */
   private static void stopCacheManagers(List<DefaultCacheManager> cacheManagers) {
     boolean interrupted = false;
     Error error = null;
     try {
       for (DefaultCacheManager manager : cacheManagers) {
         interrupted |= Thread.interrupted();
         // Read before the stop, after which the transport no longer holds the channel, closed or not
         JChannel channel = getChannel(manager);
         try {
           // As stop() does, which hides an interrupt it consumed in a CacheException. One received while waiting for
           // another thread's stop of the manager is hidden the same way here, and is not set again
           manager.stop(-1, TimeUnit.SECONDS);
         } catch (InterruptedException | RuntimeException e) { // NOSONAR the interrupt is set again below
           interrupted |= e instanceof InterruptedException;
           LOG.warn("The cache manager " + manager.getCacheManagerConfiguration().cacheManagerName()
               + " could not be stopped, the other cache managers are stopped", e);
         } catch (Error e) { // NOSONAR rethrown once the other managers are stopped
           if (error == null) {
             error = e;
           } else {
             error.addSuppressed(e);
           }
         } finally {
           interrupted |= Thread.interrupted();
           closeChannel(manager, channel);
         }
       }
     } finally {
       if (interrupted) {
         Thread.currentThread().interrupt();
       }
     }
     if (error != null) {
       throw error;
     }
   }

   /**
    * @return the channel of the transport of a cache manager, <code>null</code> if it has none or cannot be read
    */
   private static JChannel getChannel(DefaultCacheManager manager) {
     try {
       return GlobalComponentRegistry.componentOf(manager, Transport.class) instanceof JGroupsTransport transport
           ? transport.getChannel()
           : null;
     } catch (RuntimeException e) { // NOSONAR
       // The components of a stopped manager, or of one that another thread is stopping, cannot be read
       LOG.debug("The channel of the cache manager {} cannot be read",
                 manager.getCacheManagerConfiguration().cacheManagerName(),
                 e);
       return null;
     }
   }

   /**
    * Closes the channel of a stopped cache manager, unless its stop closed it. A fork of the shared channel is released
    * even when closing it fails.
    */
   private static void closeChannel(DefaultCacheManager manager, JChannel channel) {
     if (channel != null && !channel.isClosed()) {
       try {
         channel.close();
       } catch (RuntimeException e) { // NOSONAR
         LOG.warn("The channel of the cache manager {} could not be closed",
                  manager.getCacheManagerConfiguration().cacheManagerName(),
                  e);
       }
     }
   }

   /**
    * Returns the value of the ValueParam if and only if the value is not empty
    */
   private static String getValueParam(InitParams params, String key)
   {
      if (params == null)
      {
         return null;
      }
      final ValueParam vp = params.getValueParam(key);
      String result;
      if (vp == null || (result = vp.getValue()) == null || (result = result.trim()).length() == 0)
      {
         return null;
      }
      return result;
   }

   /**
    * Returns the most relevant ExoCacheCreator according to the give configuration
    */
   protected ExoCacheCreator getExoCacheCreator(ExoCacheConfig config)
   {
      ExoCacheCreator creator = mappingConfigTypeCreators.get(config.getClass());
      if (creator == null)
      {
         // No creator for this type has been found, let's try the implementation field
         creator = mappingImplCreators.get(config.getImplementation());
         if (creator == null)
         {
            // No creator can be found, we will use the default creator
            if (LOG.isInfoEnabled())
               LOG.info("No cache creator has been found for the cache '" + config.getName()
                  + "', the default one will be used.");
            return defaultCreator;
         }
      }
      if (LOG.isInfoEnabled())
         LOG.info("The cache '" + config.getName() + "' will be created with '" + creator.getClass() + "'.");
      return creator;
   }

   /**
    * A replicated cache holds state that no store holds: a node that creates it, at its first use or when it rejoins
    * the cluster, receives the entries the other nodes hold and waits for them before it serves its first read. The
    * cluster templates do not transfer it by default, and a cache invalidated rather than replicated holds data that
    * each node loads from its store, which a transfer would only copy for nothing.
    * <p>
    * The node waits for the transfer up to the template's state-transfer timeout, beyond which the cache starts
    * again without the transferred entries, with a warning, and a new transfer fills it in the background. This
    * holds for a cache mapped to a custom configuration too.
    * {@link #REPLICATED_STATE_TRANSFER} set to {@code false} keeps the template instead: the cache starts at once,
    * empty.
    * @param confBuilder the configuration of a replicated cache
    */
   protected void configureStateTransfer(ConfigurationBuilder confBuilder)
   {
      if (!"false".equalsIgnoreCase(PropertyManager.getProperty(REPLICATED_STATE_TRANSFER)))
      {
         confBuilder.clustering().stateTransfer().fetchInMemoryState(true).awaitInitialTransfer(true);
      }
   }

   /**
    * Clean the configuration template to prevent conflicts
    */
   protected void resetConfiguration(ConfigurationBuilder confBuilder)
   {
      confBuilder.memory().maxCount(-1).whenFull(EvictionStrategy.NONE);
      confBuilder.expiration().lifespan(-1L).maxIdle(-1L).wakeUpInterval(60000L);
   }

}
